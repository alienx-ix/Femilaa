package com.hakunaa.app.image

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import java.io.File
import com.hakunaa.app.core.StatusBar

/**
 * Image tool flow — Puma-style Compress / Resize / Fit screens.
 *
 * Shows the image (name, size, dimensions) at the top, then a
 * radio list of options, then Back / Next at the bottom.
 *
 * Modes:
 * - COMPRESS: quality 95/90/80/70/60/50/Custom 85, then a
 *   resolution step (keep original or pick a size).
 * - RESIZE: resolution presets (Keep, 240x534 … 3072x6828, Custom).
 * - TARGET_SIZE: target file size in KB or MB.
 * - FIT: aspect ratios (Square 1:1, 4:5, 9:16 Story, 16:9, 3:2).
 * - FIT_SOCIAL: Instagram / FB / TikTok presets.
 * - CONVERT: format PNG / JPG / WebP.
 *
 * Next applies the chosen setting and saves to Pictures/Femilaa.
 */
class ImageToolActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_IMAGE_URI = "image_uri"
        const val MODE_COMPRESS = "compress"
        const val MODE_RESIZE = "resize"
        // 2026-12-06 (LOW): MODE_TARGET_SIZE and MODE_FIT are
        // DEAD — no launcher in the app passes them (the hub only
        // opens SMART / COMPRESS / RESIZE / FIT_SOCIAL / CONVERT /
        // DP / METADATA; Target Size lives inside Compress, Fit
        // lives in FIT_SOCIAL). Their constants and branches are
        // removed; FIT_SOCIAL keeps the shared Fit screens.
        const val MODE_FIT_SOCIAL = "fit_social"
        const val MODE_CONVERT = "convert"
        const val MODE_SMART = "smart"
        const val MODE_DP = "dp"
        const val MODE_METADATA = "metadata"
    }

    private var mode = MODE_COMPRESS
    private var inputFile: File? = null
    private var inputSize: Long = 0
    private var inputW = 0
    private var inputH = 0
    private var inputUriString: String? = null
    private var inputName: String = ""
    private var step = 0 // Compress has 2 steps: quality, then resolution.
    /** Card-based option selection (Resize / Fit / Convert / DP). */
    private var selectedCardTag: String? = null
    /** Smart results currently shown (JPG rows). */
    private var smartDisplayed: MutableList<ImageCompressor.LevelResult> = mutableListOf()
    /** The Smart result currently selected for preview / save. */
    private var selectedSmartResult: ImageCompressor.LevelResult? = null
    /** v0.1.132 (Batch 16): when true, the "Best" badge is hidden
     *  on the result cards — Quality / Target / HD only (the user:
     *  "Best label theva ila.. Smart la matu pothum"). Set by
     *  showSmartResults from its fixedSizeCards flag. Smart keeps
     *  its Best / Smaller badges. */
    private var smartHideBestBadge = false
    /** v0.1.132 (Batch 16): the Resize-old ScrollView (built at
     *  runtime by buildResolutionCards) — removed on every
     *  renderStep so it never lingers on another screen. */
    private var resizeScrollView: android.widget.ScrollView? = null
    /** v0.1.131 (Batch 15): fixed card height (px) for the 2-box
     *  result screens (Quality / Target / HD) — Smart's normal
     *  ~88dp, so 1–2 cards are normal size and centred instead
     *  of weight-stretched into giant boxes. Null = the normal
     *  weight-shared cards (Smart, 5 results). Set by
     *  showSmartResults from its fixedSizeCards flag. */
    private var smartFixedCardHeightPx: Int? = null
    /** Lazily computed WebP results for the Better Compress window. */
    private var webpLazyResults: List<ImageCompressor.LevelResult>? = null
    /** Smart results currently shown are Target-size boxes. */
    private var smartTargetShown = false
    /** v0.1.146 (Batch 30): the WebP window's overlay root
     *  while it is open (null otherwise). The window is NO
     *  LONGER a Dialog — see showWebpWindow(). */
    private var webpOverlayRoot: View? = null

    /** v0.1.146 (Batch 30): remove the WebP overlay (if open).
     *  A Dialog used to swallow Back itself; the overlay is a
     *  plain View, so backStep() calls this first. */
    private fun dismissWebpWindow() {
        // 2026-12-06 (audit L-11): invalidates any in-flight
        // WebP thread — its UI post must not write into this
        // (now detached) overlay or a reopened one.
        webpGeneration++
        webpOverlayRoot?.let { root ->
            (root.parent as? ViewGroup)?.removeView(root)
            webpOverlayRoot = null
        }
    }
    /** Metadata before removal (for the Before/After view). */
    private var metadataBefore: List<Pair<String, String>> = emptyList()
    private var metadataRemovedList: List<String> = emptyList()
    /** True when the strip KEPT the orientation tag (2026-12-06,
     *  audit I-M1 — the After screen must say it was kept, not
     *  removed). */
    private var metadataOrientationKept = false
    /** The metadata-cleaned file, waiting for the user's Save
     *  tap (v0.1.203 — no auto-save: the file is only published
     *  when the user taps Save on the Before/After screen). */
    private var metadataCleanFile: File? = null
    /** True while the Metadata step-1 Save is running
     *  (2026-12-06, audit I-H8 — a double-tap used to save the
     *  cleaned file twice). */
    private var metadataSaving = false
    /** True while a Smart / Quality / Target / HD "Save selected"
     *  is running (2026-12-06, audit I-M1): saveSmartResult
     *  spawns a worker thread per tap, so a rapid double-tap
     *  published the same result to Pictures twice. Set on the
     *  UI thread before the thread starts; cleared on EVERY exit
     *  — success (Saved dialog dismiss), failure, dead activity,
     *  or a thrown save — never left stuck. */
    private var smartSaving = false
    /** The "Save selected" button that started the current save
     *  (I-M1): disabled while smartSaving, re-enabled when it
     *  clears — the FullPreviewDialog pattern. */
    private var smartSaveButton: com.google.android.material.button.MaterialButton? = null
    /** True while an HD compress run is in flight (2026-12-06,
     *  audit I-M2): the mode cards stay visible and tappable for
     *  the whole full-res encode, so a double-tap (or a Quality
     *  tap mid-run) started two concurrent runs. Cleared on every
     *  exit path — success, empty, failure. */
    private var hdRunning = false
    /** True while a Crop / DP activity launch is in flight
     *  (2026-12-06, audit I-M3): the in-tool cards had no
     *  double-tap guard, so two identical activities stacked.
     *  Cleared in onResume, when the launched activity returns. */
    private var launchingTool = false
    /** Generation of the WebP window's background run (2026-12-06,
     *  audit L-11): a stale thread's UI post must not write into
     *  a dismissed / reopened overlay. Bumped on every open and
     *  every dismiss; the thread checks it before touching views. */
    private var webpGeneration = 0
    /** Saved state waiting to be applied once the input loads
     *  (2026-12-06, audit I-M4 — the load is async). */
    private var pendingRestore: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_tool)
        pendingRestore = savedInstanceState

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_COMPRESS
        val uriString = intent.getStringExtra(EXTRA_IMAGE_URI)
        if (uriString == null) {
            Toast.makeText(this, "No image", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val uri = Uri.parse(uriString)
        inputUriString = uriString
        inputName = FileUtils.fileName(contentResolver, uri)
        Thread {
            try {
                // 2026-12-06 (audit I-H7): copyUriToCache now
                // returns null when the source cannot be read —
                // never adopt a stale "input_image" from a previous
                // pick. (I-H10) TIFF cannot be decoded here at all
                // and HEIC needs the FFmpeg decode below — say so
                // instead of running the ladders on a blank image
                // and answering "Already optimized".
                var file = FileUtils.copyUriToCache(this, uri, "input_image")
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
                // v0.1.356: animated GIF warning — tools use
                // the first frame only, never silently.
                if (ImageCompressor.isAnimatedImage(file)) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "Animated image: tools use the first frame only",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                if (ImageCompressor.formatOf(file) == ImageCompressor.Format.HEIC) {
                    // 2026-12-06 (audit I-H10): an FFmpeg HEIC
                    // decode helper already exists
                    // (ImageCompressor.decodeHeicToPng, used by
                    // Convert) — decode to a temp PNG and work on
                    // that, so Smart / Quality / HD / Target all
                    // work on HEIC photos instead of dead-ending.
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
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, options)
                if (options.outWidth <= 0 || options.outHeight <= 0) {
                    runOnUiThread {
                        Toast.makeText(this, "This format can't be opened here", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    return@Thread
                }
                // 2026-12-06 (audit I-M2): inputW/H are the
                // EXIF-CORRECTED dimensions — the raw stored bounds
                // are swapped on a portrait EXIF photo, so the
                // header, the Compare "Before" line and the Custom
                // dialog's prefilled Width/Height were all
                // transposed. The thumbnail decode below is
                // EXIF-aware too, so the dims now match the thumb.
                val (correctedW, correctedH) = FileUtils.exifCorrectedDims(
                    file.absolutePath, options.outWidth, options.outHeight
                )
                // 2026-12-06 (LOW): the thumbnail decode runs on
                // THIS thread, not on the UI thread — a 1024px
                // decode on the main thread janked on large files.
                // v0.1.260 (audit H10): thumbnail — decode capped
                // at 1024px, not full-res (a 50 MP photo decoded
                // at full res is ~200 MB and crashes the app).
                // EXIF-aware too, so a portrait photo shows
                // upright in the thumbnail.
                val bitmap = FileUtils.decodeBitmapWithExif(file.absolutePath, 1024)
                // Best effort: keep the source URI readable if the
                // activity is recreated (e.g. process death).
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Throwable) { }
                runOnUiThread {
                    inputFile = file
                    // v0.1.270 (C5): register the adopted input
                    // in-use so cleanExpired cannot delete it
                    // mid-session; dropped again in onDestroy.
                    try { CacheManager.markInUse(file) } catch (_: Throwable) { }
                    inputSize = file.length()
                    inputW = correctedW
                    inputH = correctedH
                    findViewById<TextView>(R.id.tvImageName).text = FileUtils.fileName(contentResolver, uri)
                    findViewById<TextView>(R.id.tvImageInfo).text =
                        "${FileUtils.formatSize(inputSize)} • ${ImageCompressor.formatOf(file).name}\n${inputW} × ${inputH} px"
                    findViewById<ImageView>(R.id.ivThumb).setImageBitmap(bitmap)
                    renderStep()
                    // 2026-12-06 (audit I-M4): restore the step /
                    // mode / results lost on process death; Smart
                    // re-runs only when nothing was saved.
                    if (!restoreToolState() && mode == MODE_SMART) runSmartCompress()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBack).setOnClickListener { backStep() }

        // System Back must step back within the tool (not exit it outright).
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { backStep() }
        })

        // Dark: bg_search is a white pill; the input text/hint
        // are night-aware, so the pill is set through AppTheme
        // at creation (Light = exact bg_search shape/colours).
        findViewById<android.widget.EditText>(R.id.etTargetSize).apply {
            background = searchPillBackground()
            setTextColor(getColor(R.color.femilaa_text))
            setHintTextColor(getColor(R.color.femilaa_text_secondary))
        }
        findViewById<View>(R.id.unitContainer).background = searchPillBackground()
        findViewById<android.widget.EditText>(R.id.etTargetSize).addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                findViewById<android.widget.EditText>(R.id.etTargetSize)
                    .background = searchPillBackground()
            }
        })

        findViewById<TextView>(R.id.tvUnitKb).setOnClickListener {
            targetUnitIsMb = false
            updateUnitToggle()
        }
        findViewById<TextView>(R.id.tvUnitMb).setOnClickListener {
            targetUnitIsMb = true
            updateUnitToggle()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
            .setOnClickListener { next() }
        // Top X: same as Back — step back inside the tool, or ask first.
        findViewById<ImageView>(R.id.btnClose).setOnClickListener { backStep() }
    }

    /** One Back press: step back inside the tool, or ask before leaving.
     *  Quality mode never lands on the resolution step (step 2) — going
     *  back from the results (step 3) returns to the Quality cards (1).
     *  HD Compress never lands on the (removed) size step either —
     *  back from the HD result (step 2) returns to the mode cards (0). */
    private fun backStep() {
        // v0.1.146 (Batch 30): Back closes the WebP overlay
        // first — exactly like the old Dialog's Back. Nothing
        // else in the tool steps back while it is open.
        if (webpOverlayRoot != null) {
            dismissWebpWindow()
            return
        }
        if (mode == MODE_COMPRESS && step > 0) {
            step = if (compressMode == 1 && step == 3) 1
                else if (compressMode == 3) 0
                else step - 1
            renderStep()
        } else {
            attemptLeave()
        }
    }

    override fun onResume() {
        super.onResume()
        // 2026-12-06 (audit I-M3): a launched Crop / DP activity
        // has returned — a second legitimate launch must work
        // again. (Also clears the guard if the launch never left,
        // e.g. startActivity threw — the launcher clears it too.)
        launchingTool = false
    }

    private fun titleForMode(): String = when (mode) {
        MODE_RESIZE -> "Resize"
        MODE_FIT_SOCIAL -> "Fit to social media"
        MODE_CONVERT -> "Convert"
        MODE_SMART -> "Smart Compress"
        MODE_DP -> "DP Crop"
        MODE_METADATA -> "Remove Metadata"
        else -> "Compress"
    }

    /** 2026-12-06 (audit I-M4): save the small state — mode,
     *  step, compress sub-mode, quality choice, selected card,
     *  DP outer-area choice and the Smart/Quality/HD/Target
     *  results (as file paths, rebuilt on restore) — so process
     *  death does not lose the user's place. The input itself is
     *  re-derived from the intent extra on recreate. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("mode", mode)
        outState.putInt("step", step)
        outState.putInt("compress_mode", compressMode)
        outState.putInt("quality_choice", qualityChoice)
        selectedCardTag?.let { outState.putString("selected_card", it) }
        outState.putString("dp_bg", dpBackground.name)
        outState.putInt("dp_color", dpBgColor)
        outState.putStringArrayList(
            "smart_results",
            ArrayList(smartResults.map {
                listOf(it.label, it.format.name, it.quality.toString(), it.file.absolutePath, it.size.toString(), it.savingPercent.toString()).joinToString("\u0001")
            })
        )
        selectedSmartResult?.let { outState.putString("selected_smart", it.file.absolutePath) }
        outState.putBoolean("smart_target_shown", smartTargetShown)
    }

    /** Restore the state saved in onSaveInstanceState. Called
     *  once the input has loaded; returns true when a saved
     *  results screen was re-shown (so Smart does not re-run).
     *  Result files live in cacheDir, so they survive process
     *  death — only files still on disk are re-shown. */
    private fun restoreToolState(): Boolean {
        val saved = pendingRestore ?: return false
        pendingRestore = null
        step = saved.getInt("step", step)
        // Metadata step 1 cannot be restored — its cleaned file
        // is not persisted — so step back to the metadata list
        // (the user taps Remove again; nothing is lost that the
        // cache expiry would not have taken anyway).
        if (mode == MODE_METADATA && step == 1) {
            step = 0
            renderStep()
            return false
        }
        compressMode = saved.getInt("compress_mode", compressMode)
        smartTargetShown = saved.getBoolean("smart_target_shown", false)
        qualityChoice = saved.getInt("quality_choice", qualityChoice)
        selectedCardTag = saved.getString("selected_card")
        try {
            saved.getString("dp_bg")?.let { dpBackground = ImageCompressor.DpBackground.valueOf(it) }
        } catch (_: Throwable) { }
        dpBgColor = saved.getInt("dp_color", dpBgColor)
        // Paint the saved step/mode now, even when no results
        // were saved (e.g. the Quality cards) — otherwise the
        // screen would show the fresh step 0 under the saved
        // step fields.
        renderStep()
        val rawResults = saved.getStringArrayList("smart_results").orEmpty()
        val rebuilt = rawResults.mapNotNull { line ->
            val parts = line.split("\u0001")
            if (parts.size != 6) return@mapNotNull null
            val file = File(parts[3])
            if (!file.exists() || file.length() == 0L) return@mapNotNull null
            val format = try {
                ImageCompressor.Format.valueOf(parts[1])
            } catch (_: Throwable) {
                return@mapNotNull null
            }
            ImageCompressor.LevelResult(
                parts[0], format, parts[2].toIntOrNull() ?: 0,
                file, parts[4].toLongOrNull() ?: file.length(),
                parts[5].toIntOrNull() ?: 0
            )
        }
        if (rebuilt.isEmpty()) return false
        smartResults = rebuilt
        val selectedPath = saved.getString("selected_smart")
        selectedSmartResult = rebuilt.firstOrNull { it.file.absolutePath == selectedPath }
        // Same allowWebp / card rules as the original runs: Smart
        // allows WebP only for a WebP input; Quality / Target /
        // HD always do (their WebP box is shown directly).
        val inputIsWebp = inputFile?.let {
            ImageCompressor.formatOf(it) == ImageCompressor.Format.WEBP
        } == true
        val isTwoBox = compressMode == 1 || compressMode == 2 || compressMode == 3
        val allowWebp = (mode == MODE_SMART && inputIsWebp) || isTwoBox
        showSmartResults(
            rebuilt,
            allowWebp = allowWebp,
            fixedSizeCards = isTwoBox || smartTargetShown,
            showBetterButton = mode == MODE_SMART
        )
        return true
    }

    /** Input pill, same shape as bg_search / bg_input_error
     *  (24dp radius, white fill, 1dp #D9DEE6 outline; error =
     *  2dp #D32F2F outline), colours through AppTheme at
     *  creation — Light exact, Dark sampled surface/border
     *  (red error outline kept) under night-aware input text. */
    private fun searchPillBackground(error: Boolean = false): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * density
            setColor(AppTheme.bg(android.graphics.Color.WHITE))
            if (error) {
                setStroke((2 * density).toInt(), AppTheme.border(0xFFD32F2F.toInt()))
            } else {
                setStroke((1 * density).toInt(), AppTheme.border(0xFFD9DEE6.toInt()))
            }
        }
    }

    private fun renderStep() {
        // v0.1.132: the Resize-old ScrollView (if any) is removed
        // on every step change — it is rebuilt by
        // buildResolutionCards when Resize is shown again, and
        // must never linger on another screen.
        resizeScrollView?.let {
            findViewById<LinearLayout>(R.id.contentArea).removeView(it)
        }
        resizeScrollView = null
        findViewById<TextView>(R.id.tvTitle).text = titleForMode()
        val group = findViewById<RadioGroup>(R.id.rgOptions)
        group.removeAllViews()
        group.visibility = View.VISIBLE
        findViewById<LinearLayout>(R.id.resultsContainer).visibility = View.GONE
        findViewById<LinearLayout>(R.id.targetSizeContainer).visibility = View.GONE
        findViewById<LinearLayout>(R.id.modeContainer).visibility = View.GONE
        findViewById<LinearLayout>(R.id.qualityContainer).visibility = View.GONE
        findViewById<LinearLayout>(R.id.cardsContainer).visibility = View.GONE
        findViewById<LinearLayout>(R.id.metadataContainer).visibility = View.GONE
        findViewById<LinearLayout>(R.id.betterCompressBar).visibility = View.GONE
        findViewById<LinearLayout>(R.id.saveBar).visibility = View.GONE
        val nextBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
        // Tapping IS the action (no Next) for: Compress step 0, Quality
        // cards, Fit to social media, DP shapes, Metadata step 0.
        // Smart Compress: step 0 is working (no Next), step 1 shows results (Done).
        nextBtn.visibility = if ((mode == MODE_COMPRESS && (step == 0 || (step == 1 && compressMode == 1))) ||
            (mode == MODE_SMART && step == 0) ||
            mode == MODE_FIT_SOCIAL || mode == MODE_DP ||
            (mode == MODE_METADATA && step == 0)) View.GONE else View.VISIBLE
        nextBtn.text = if ((mode == MODE_COMPRESS && isCompressDoneStep()) ||
            (mode == MODE_SMART && step == 1)) "Done"
            // v0.1.203: Metadata step 1 shows "Save", not "Done"
            // (user 2026-11-30) — the cleaned file is only saved
            // when the user taps this button.
            else if (mode == MODE_METADATA && step == 1) "Save"
            else if (mode == MODE_CONVERT) "Convert" else "Next"
        // HD Compress NEVER has a size step: one tap, no options. If
        // anything lands here with compressMode 3 (e.g. a stale step),
        // go back to the mode cards instead of showing size options.
        if (mode == MODE_COMPRESS && compressMode == 3 && step == 1) step = 0
        val subtitle = findViewById<TextView>(R.id.tvSubtitle)
        when (mode) {
            MODE_COMPRESS -> {
                when (step) {
                    0 -> {
                        subtitle.text = "Choose how to compress"
                        group.visibility = View.GONE
                        findViewById<LinearLayout>(R.id.modeContainer).visibility = View.VISIBLE
                        buildCompressModeCards()
                    }
                    1 -> when (compressMode) {
                        1 -> {
                            subtitle.text = "Reduce file size, choose quality"
                            group.visibility = View.GONE
                            findViewById<LinearLayout>(R.id.qualityContainer).visibility = View.VISIBLE
                            buildQualityCards()
                        }
                        2 -> {
                            subtitle.text = "Enter the target size"
                            group.visibility = View.GONE
                            findViewById<LinearLayout>(R.id.targetSizeContainer).visibility = View.VISIBLE
                        }
                        // No branch 3: HD Compress has NO size step
                        // (removed — HD is one tap, JPEG 95, full
                        // resolution). The guard above also forces
                        // step 1 + compressMode 3 back to step 0.
                    }
                    2 -> when (compressMode) {
                        1 -> {
                            // Quality NEVER shows the resolution step (fix 3):
                            // jump straight to the results instead.
                            if (smartResults.isNotEmpty()) {
                                step = 3
                                renderStep()
                                // v0.1.131: same 2-box params as
                                // runQualitySmartResults — fixed
                                // normal-size boxes, no Better
                                // button (the WebP box is shown
                                // directly). The defaults would
                                // re-stretch them into giant boxes.
                                showSmartResults(
                                    smartResults, allowWebp = true,
                                    fixedSizeCards = true, showBetterButton = false
                                )
                            } else {
                                runQualitySmartResults()
                            }
                        }
                        else -> {
                            subtitle.text = "Compressed — see the result below"
                            group.visibility = View.GONE
                            findViewById<LinearLayout>(R.id.resultsContainer).visibility = View.VISIBLE
                        }
                    }
                    else -> {
                        subtitle.text = "Tap View on a result to see it, then Save"
                        group.visibility = View.GONE
                        findViewById<LinearLayout>(R.id.resultsContainer).visibility = View.VISIBLE
                    }
                }
            }
            MODE_SMART -> {
                if (step == 0) {
                    subtitle.text = "Trying all levels…"
                    group.visibility = View.GONE
                } else {
                    subtitle.text = "Tap View on a result to see it, then Save"
                    group.visibility = View.GONE
                    findViewById<LinearLayout>(R.id.resultsContainer).visibility = View.VISIBLE
                }
            }
            MODE_RESIZE -> {
                subtitle.text = "Change photo resolution"
                group.visibility = View.GONE
                buildResolutionCards()
            }
            MODE_FIT_SOCIAL -> {
                subtitle.text = "Fit to Instagram, FB, WhatsApp, TikTok and more"
                group.visibility = View.GONE
                buildAspectCards()
            }
            MODE_CONVERT -> {
                subtitle.text = "Change format to JPG, PNG, WebP, GIF, TIFF, BMP, AVIF"
                group.visibility = View.GONE
                buildFormatCards()
            }
            MODE_DP -> {
                subtitle.text = "Choose a DP shape"
                group.visibility = View.GONE
                buildDpCards()
            }
            MODE_METADATA -> {
                if (step == 0) {
                    subtitle.text = "This photo's metadata"
                    group.visibility = View.GONE
                    buildMetadataRows()
                } else {
                    subtitle.text = "Metadata removed"
                    group.visibility = View.GONE
                    buildMetadataAfterRows()
                }
            }
        }
        updateImageHeader()
    }

    /** Compress step 0 (mode cards) — COMPLETE redesign
     *  (v0.1.125): the photo is the hero and takes ALL spare
     *  height (the header itself is weight 1, the photo inside it
     *  is weight 1 too), shown WHOLE with FIT_CENTER — never
     *  cropped, never cut off (the v0.1.124 240dp CENTER_CROP band
     *  showed only the middle of the photo). The mode rows below
     *  are fixed 88dp each. The content area wraps in this step,
     *  so the photo grows/shrinks with the phone and there is
     *  never a gap before Back. Every other screen keeps the
     *  small thumbnail header — 88dp with rounded corners, a bold
     *  16sp name, and size • format • resolution clearly visible. */
    private fun updateImageHeader() {
        val density = resources.displayMetrics.density
        val thumb = findViewById<ImageView>(R.id.ivThumb)
        val parent = thumb.parent as LinearLayout
        val textCol = parent.getChildAt(1) as LinearLayout
        val name = findViewById<TextView>(R.id.tvImageName)
        val info = findViewById<TextView>(R.id.tvImageInfo)
        val big = mode == MODE_COMPRESS && step == 0
        if (big) {
            // Header takes all spare height; content area wraps.
            parent.orientation = LinearLayout.VERTICAL
            (parent.layoutParams as LinearLayout.LayoutParams).apply {
                height = 0
                weight = 1f
            }
            findViewById<LinearLayout>(R.id.contentArea).apply {
                (layoutParams as LinearLayout.LayoutParams).apply {
                    height = LinearLayout.LayoutParams.WRAP_CONTENT
                    weight = 0f
                }
            }
            // Whole photo, FIT_CENTER — never cropped.
            thumb.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
            thumb.scaleType = ImageView.ScaleType.FIT_CENTER
            thumb.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(getColor(R.color.femilaa_surface))
                cornerRadius = 16f * density
            }
            thumb.clipToOutline = true
            textCol.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * density).toInt() }
            name.textSize = 18f
            name.setTypeface(null, android.graphics.Typeface.BOLD)
            info.textSize = 15f
        } else {
            // Restore: header wraps, content area fills.
            (parent.layoutParams as LinearLayout.LayoutParams).apply {
                height = LinearLayout.LayoutParams.WRAP_CONTENT
                weight = 0f
            }
            findViewById<LinearLayout>(R.id.contentArea).apply {
                (layoutParams as LinearLayout.LayoutParams).apply {
                    height = 0
                    weight = 1f
                }
            }
            parent.orientation = LinearLayout.HORIZONTAL
            thumb.layoutParams = LinearLayout.LayoutParams(
                (88 * density).toInt(), (88 * density).toInt()
            )
            thumb.scaleType = ImageView.ScaleType.CENTER_CROP
            thumb.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(getColor(R.color.femilaa_outline))
                cornerRadius = 12f * density
            }
            thumb.clipToOutline = true
            textCol.layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = (12 * density).toInt() }
            name.textSize = 16f
            name.setTypeface(null, android.graphics.Typeface.BOLD)
            info.textSize = 14f
        }
    }

    /** Clean selectable card rows (title + subtitle), selected one
     *  highlighted teal. Used by Resize / Fit / Convert / DP.
     *  When [ratioIndicator] is given (aspect cards), a small
     *  bordered rectangle drawn in the card's proportions sits at
     *  the left of the title. When [badgeProvider] is given (Fit to
     *  social media), the exact platform logo (vector drawable,
     *  drawn in code — no downloaded assets) sits on its real
     *  brand background: Instagram's gradient, Facebook's blue
     *  circle, WhatsApp's green circle, YouTube's full red
     *  play-button mark (no circle behind it). When [centerText]
     *  is true the title/subtitle are centre-aligned and the title
     *  is larger + bold. */
    private fun buildOptionCards(
        options: List<Triple<String, String, String>>,
        selected: String?,
        onSelect: (String) -> Unit,
        ratioIndicator: ((String) -> Pair<Float, Float>?)? = null,
        centerText: Boolean = false,
        badgeProvider: ((String) -> Pair<Int, android.graphics.drawable.Drawable>?)? = null,
        // When true, the cards share the screen height (each card
        // weight 1, min 64dp) — used by Fit to social media and
        // Convert, so they fill ONE screen with no scroll and no
        // gap below the last card (v0.1.124).
        weightCards: Boolean = false,
        // When true, tighter vertical padding (Convert's 7 cards).
        compact: Boolean = false,
        // When given, the ratio indicator shows the ACTUAL photo
        // cropped to that aspect (Fit to social media) instead of
        // an empty outline rectangle (v0.1.124).
        previewProvider: ((String) -> android.graphics.Bitmap?)? = null,
        // v0.1.131 (Batch 15): when true (default), the list gets
        // the 8dp room below the last card + clipToPadding=false
        // (v0.1.129/130 shadow fix). Resize passes false — the
        // user wants its OLD menu back, exactly as in v0.1.128
        // (no bottom room, default clipping). Every other list
        // keeps the fix.
        lastBoxRoom: Boolean = true,
        // v0.1.132 (Batch 16): when set, the cards are built into
        // this container instead of R.id.cardsContainer — Resize
        // (old menu) builds into its own ScrollView's inner
        // container. The layout-params block below only applies
        // to the shared cardsContainer.
        targetContainer: LinearLayout? = null,
        // v0.1.203: when true, EVERY card gets a border — the
        // unselected ones get a subtle 1dp outline so each box
        // is clearly visible (Convert, user 2026-11-30: "Oru
        // oru Box ku Professional a border potalama? Don't
        // change other things.. Only border for the clear
        // view"). Default false — other tools keep their
        // borderless unselected cards. The selected card keeps
        // its 2dp teal border.
        borderAll: Boolean = false
    ) {
        val container = targetContainer ?: findViewById<LinearLayout>(R.id.cardsContainer)
        container.removeAllViews()
        container.visibility = View.VISIBLE
        if (targetContainer == null) {
            (container.layoutParams as LinearLayout.LayoutParams).apply {
                height = if (weightCards) 0 else LinearLayout.LayoutParams.WRAP_CONTENT
                weight = if (weightCards) 1f else 0f
            }
        }
        val density = resources.displayMetrics.density
        // v0.1.129: a little room BELOW the last card, so its
        // shadow is never clipped — the last box in every list
        // gets the same treatment.
        // v0.1.130: the padding alone NEVER worked — clipToPadding
        // defaults to true, which clips every child's shadow to
        // the padding box, so a shadow falling into the bottom
        // padding is cut at the card's edge. clipToPadding=false
        // lets the shadow draw into the padding. That is why the
        // v0.1.129 last-box shadow was still missing on the phone.
        // v0.1.131: Resize (lastBoxRoom=false) gets the OLD menu
        // back — no bottom room, default clipping, exactly as in
        // v0.1.128. Set explicitly (not skipped) because this
        // container is reused across screens and may still carry
        // another list's padding.
        if (lastBoxRoom) {
            container.setPadding(0, 0, 0, (8 * density).toInt())
            container.clipToPadding = false
        } else {
            container.setPadding(0, 0, 0, 0)
            container.clipToPadding = true
        }
        val gapPx = (8 * density).toInt()
        for ((index, opt) in options.withIndex()) {
            val (tag, title, subtitle) = opt
            val isSelected = tag == selected
            // Convert (borderAll): a plain LinearLayout +
            // GradientDrawable, NOT a MaterialCardView — the M3
            // surface tint turns a white MaterialCardView light
            // blue-grey, so the selected teal box does not stand
            // out. The plain card renders EXACT colours: unselected
            // near-white (#FFFFFF), selected light teal (#E0F2F1),
            // with the same 16dp radius + 2dp elevation shadow.
            // (User 2026-11-30: background near-white so the
            // selected option is clear.) Other tools keep the
            // MaterialCardView, untouched.
            val card: ViewGroup = if (borderAll) {
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 16f * density
                        setColor(
                            AppTheme.bg(
                                if (isSelected) 0xFFE0F2F1.toInt() else 0xFFFFFFFF.toInt()
                            )
                        )
                        if (isSelected) {
                            setStroke((2 * density).toInt(), getColor(R.color.femilaa_teal))
                        } else {
                            setStroke((1 * density).toInt(), getColor(R.color.femilaa_outline))
                        }
                    }
                    elevation = 2f * density
                    clipToOutline = true
                }
            } else {
                com.google.android.material.card.MaterialCardView(this).apply {
                    radius = 16f * density
                    cardElevation = 2f * density
                    setCardBackgroundColor(
                        if (isSelected) AppTheme.bg(0xFFE0F2F1.toInt())
                        else getColor(R.color.femilaa_surface)
                    )
                    strokeWidth = if (isSelected) (2 * density).toInt() else 0
                    strokeColor = getColor(R.color.femilaa_teal)
                }
            }
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val vPad = ((if (compact) 8f else 14f) * density).toInt()
                setPadding(
                    (16 * density).toInt(), vPad,
                    (16 * density).toInt(), vPad
                )
            }
            val ratio = ratioIndicator?.invoke(tag)
            if (ratio != null) {
                // 48dp tall, width = 48 x aspect, capped at 96dp.
                val aspect = (ratio.first / ratio.second).coerceIn(0.3f, 2.5f)
                val hPx = (48 * density).toInt()
                val wPx = ((48 * aspect).coerceIn(16f, 96f) * density).toInt()
                val preview = previewProvider?.invoke(tag)
                if (preview != null) {
                    // The ACTUAL photo, cropped to this aspect —
                    // the frame no longer looks empty.
                    val pv = ImageView(this).apply {
                        setImageBitmap(preview)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setStroke((2 * density).toInt(), getColor(R.color.femilaa_teal))
                            cornerRadius = 4f * density
                        }
                        clipToOutline = true
                        layoutParams = LinearLayout.LayoutParams(wPx, hPx).apply {
                            marginEnd = (12 * density).toInt()
                        }
                    }
                    inner.addView(pv)
                } else {
                    val indicator = View(this).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(android.graphics.Color.TRANSPARENT)
                            setStroke((2 * density).toInt(), getColor(R.color.femilaa_teal))
                            cornerRadius = 4f * density
                        }
                        layoutParams = LinearLayout.LayoutParams(wPx, hPx).apply {
                            marginEnd = (12 * density).toInt()
                        }
                    }
                    inner.addView(indicator)
                }
            }
            val badge = badgeProvider?.invoke(tag)
            if (badge != null) {
                // Platform logo: the exact mark, drawn in code
                // (vector drawable, no downloaded assets), on its
                // real brand background (supplied by the provider).
                val badgeView = ImageView(this).apply {
                    setImageResource(badge.first)
                    setPadding(
                        (8 * density).toInt(), (8 * density).toInt(),
                        (8 * density).toInt(), (8 * density).toInt()
                    )
                    background = badge.second
                    layoutParams = LinearLayout.LayoutParams(
                        (40 * density).toInt(), (40 * density).toInt()
                    ).apply {
                        marginEnd = (12 * density).toInt()
                    }
                }
                inner.addView(badgeView)
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val tvTitle = TextView(this).apply {
                text = title
                textSize = if (centerText) 18f else 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
                if (centerText) {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
            }
            textCol.addView(tvTitle)
            if (subtitle.isNotEmpty()) {
                val tvSub = TextView(this).apply {
                    // A second line (after "\n") is the "Works on"
                    // compatibility line — DARK teal (v0.1.253): the
                    // bright teal was unreadable at 12–13sp on white.
                    text = if (subtitle.contains("\n")) {
                        val parts = subtitle.split("\n", limit = 2)
                        android.text.SpannableStringBuilder().apply {
                            append(parts[0])
                            append("\n")
                            val start = length
                            append(parts[1])
                            setSpan(
                                android.text.style.ForegroundColorSpan(
                                    getColor(R.color.femilaa_teal_dark)
                                ),
                                start, length,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        }
                    } else subtitle
                    // Compact cards (Convert/Resize) use 12sp so
                    // the "Works on" line fits on ONE line (v0.1.125).
                    textSize = if (compact) 12f else 13f
                    setTextColor(getColor(R.color.femilaa_text_secondary))
                    if (centerText) {
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    }
                }
                textCol.addView(tvSub)
            }
            inner.addView(textCol)
            card.addView(inner)
            // No minimum height (v0.1.125): a 64dp min broke the
            // 12 Resize rows sharing one screen (they need ~44dp).
            val params = if (weightCards) {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0, 1f
                )
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            if (index > 0) params.topMargin = gapPx
            card.layoutParams = params
            card.setOnClickListener { onSelect(tag) }
            container.addView(card)
        }
    }

    /** Resize: Custom FIRST (exam photos need exact sizes), then
     *  the presets. NOTHING is pre-selected — the user picks a
     *  size. ("Keep resolution" was removed: Resize means changing
     *  the size.) Tapping Custom selects it AND opens the
     *  value-entry dialog at once. */
    private fun buildResolutionCards() {
        val options = mutableListOf<Triple<String, String, String>>()
        options.add(
            Triple(
                "Custom: ${inputW}x${inputH}",
                "Custom: ${inputW}x${inputH}",
                // v0.1.132 (Batch 16): the OLD subtitle is back —
                // "Enter your own size — for exam forms", exactly
                // as in v0.1.117–v0.1.124. This is the "for Govt"
                // the user remembers (exam forms are Govt forms
                // for him); v0.1.125 removed it for the weight-
                // shared rows, and the user calls that menu
                // "very worst" and wants this old UI back.
                // 2026-12-06 (audit I-M2): the wording now says
                // "fit inside" — resize never upscales and fits
                // inside the size, it does not produce it exactly.
                "Enter a size to fit inside — for exam forms"
            )
        )
        for (p in listOf(
            "240x534", "360x800", "480x1068", "600x1334", "768x1708",
            "1024x2276", "1200x2668", "1280x2844", "1152x2560",
            "1440x3200", "3072x6828"
        )) options.add(Triple(p, "Fits inside ${p.replace("x", "×")}", ""))
        // v0.1.132 (Batch 16): the OLD menu (v0.1.123) — roomy
        // WRAP_CONTENT cards (14dp padding, 8dp gaps), NOT the
        // weight-shared ~44dp compact rows of v0.1.125–v0.1.131.
        // The old menu scrolled (v0.1.123 had a ScrollView), so
        // it lives in its own ScrollView — Resize-only, no other
        // screen uses it, and the no-scroll rule still holds
        // everywhere else. NOTE: this deliberately overrides the
        // Batch 9 no-scroll rule for this ONE menu, because the
        // user explicitly asked for that batch's UI.
        val contentArea = findViewById<LinearLayout>(R.id.contentArea)
        val scroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isVerticalScrollBarEnabled = false
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // ScrollView is a FrameLayout — its children use
            // FrameLayout.LayoutParams (ScrollView has no nested
            // LayoutParams class of its own).
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(inner)
        contentArea.addView(scroll)
        resizeScrollView = scroll
        buildOptionCards(options, selectedCardTag, onSelect = { tag ->
            selectedCardTag = tag
            renderStep()
            // Tapping Custom selects it AND opens the WxH dialog.
            if (tag.startsWith("Custom")) showCustomSizeDialog()
        }, weightCards = false, compact = false,
        // v0.1.131 (Batch 15): Resize is NOT touched — the OLD
        // menu, no 8dp bottom room, no clipToPadding change.
        lastBoxRoom = false, targetContainer = inner)
    }

    /** Fit to social media: aspect cards. Tapping one opens the
     *  crop preview (adjustable frame). Tags are unique per
     *  platform ("1:1:ig_post" vs "1:1:fb_profile") so only the
     *  tapped card highlights, and nothing is pre-selected.
     *  Each card shows a small ratio-shape indicator plus the
     *  exact platform logo (drawn in code), with centre-aligned
     *  bold ratio text. Includes a WhatsApp DP (profile photo)
     *  card.
     *  2026-12-06 (LOW): the old MODE_FIT list (Square / Portrait
     *  4:5 / Story 9:16 / Landscape 16:9 / Photo 3:2, selected +
     *  Next) is removed with the dead mode — this screen is
     *  FIT_SOCIAL only now. */
    private fun buildAspectCards() {
        val options = listOf(
            Triple("1:1:ig_post", "1:1", "Instagram post (square)"),
            Triple("4:5:ig_feed", "4:5", "Instagram feed (portrait)"),
            Triple("9:16:story", "9:16", "Instagram / TikTok / WhatsApp story"),
            Triple("16:9:cover", "16:9", "Facebook / YouTube cover"),
            Triple("1:1:fb_profile", "1:1", "Facebook profile"),
            Triple("1:1:wa_dp", "1:1", "WhatsApp DP (profile photo)")
        )
        // FIT_SOCIAL starts with nothing selected.
        // v0.1.131 (Batch 15): NO side previews on Fit-to-social
        // cards — the user wants just the box (logo + aspect +
        // label), the old way before v0.1.124. The preview
        // bitmaps are not computed anymore, and previewProvider
        // is null (the card shows the empty outline frame).
        buildOptionCards(
            options, selectedCardTag,
            onSelect = { tag ->
                selectedCardTag = tag
                // Aspect is the tag prefix ("1:1" of "1:1:ig_post").
                val parts = tag.split(":")
                launchCropActivity(
                    parts.getOrNull(0)?.toIntOrNull() ?: 1,
                    parts.getOrNull(1)?.toIntOrNull() ?: 1,
                    circle = false
                )
            },
            ratioIndicator = { tag ->
                val parts = tag.split(":")
                val w = parts.getOrNull(0)?.toFloatOrNull()
                val h = parts.getOrNull(1)?.toFloatOrNull()
                if (w != null && h != null && w > 0 && h > 0) w to h else null
            },
            // Centre-aligned bold ratio text + the exact platform
            // logo per card (vector drawable, drawn in code — no
            // downloaded assets), on its real brand background
            // (Instagram gradient, Facebook blue, WhatsApp green,
            // YouTube's red rounded rectangle — all the same 40dp
            // badge size, so no logo looks smaller than the others).
            centerText = true,
            badgeProvider = { tag ->
                when (tag) {
                    "1:1:ig_post", "4:5:ig_feed", "9:16:story" ->
                        R.drawable.ic_logo_instagram to instagramBadgeBackground()
                    "16:9:cover" ->
                        R.drawable.ic_logo_youtube_play to youtubeBadgeBackground()
                    "1:1:fb_profile" ->
                        R.drawable.ic_logo_facebook to brandCircleBackground(0xFF1877F2.toInt())
                    "1:1:wa_dp" ->
                        R.drawable.ic_logo_whatsapp to brandCircleBackground(0xFF25D366.toInt())
                    else -> null
                }
            },
            // No scroll, no gap, per the no-scroll rule.
            weightCards = true,
            // v0.1.131 (Batch 15): no side previews (see above) —
            // the outline frame + logo + text is the whole card.
            previewProvider = null
        )
    }

    /** A solid brand-colour circle, used behind a platform logo. */
    private fun brandCircleBackground(color: Int): android.graphics.drawable.Drawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    /** Instagram's REAL badge (v0.1.125): the official 5-stop
     *  gradient — yellow → orange → pink → purple → blue,
     *  bottom-left to top-right, as on the real logo. The old
     *  3-stop purple→pink→orange read as flat pink at 40dp. */
    private fun instagramBadgeBackground(): android.graphics.drawable.Drawable =
        GradientDrawable(
            GradientDrawable.Orientation.BL_TR,
            intArrayOf(
                0xFFFEDA75.toInt(), 0xFFFA7E1E.toInt(), 0xFFD62976.toInt(),
                0xFF962FBF.toInt(), 0xFF4F5BD5.toInt()
            )
        ).apply { shape = GradientDrawable.OVAL }

    /** YouTube's badge: the red rounded rectangle, filled to the
     *  same 40dp footprint as the other (circular) badges, with
     *  the white play triangle on top — so it no longer looks
     *  smaller than the Instagram / Facebook / WhatsApp badges. */
    private fun youtubeBadgeBackground(): android.graphics.drawable.Drawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0xFFFF0000.toInt())
            cornerRadius = 8f * resources.displayMetrics.density
        }

    /** Convert: premium format cards. Each card says what the
     *  format IS, then a dark-teal "Works on" line (v0.1.253 —
     *  the bright teal was unreadable) — clearly where it
     *  works/plays, including the honest limits (TIFF does NOT
     *  open in Android Gallery — desktop viewers only; WebP/AVIF
     *  are NOT for Govt forms). Includes GIF (FFmpeg, new in
     *  v0.1.123). HEIC is NOT an output — this FFmpeg build has
     *  no HEIF muxer — but HEIC photos CAN be converted FROM
     *  (decoded with FFmpeg) to any format here. */
    private fun buildFormatCards() {
        // Short subtitles (v0.1.125): every card is title + 2
        // short lines, each ≤ 48 chars, so the "Works on" line
        // never wraps — 7 cards × ~72dp fit one screen by weight.
        // The v0.1.124 long lines wrapped and the 7th card went
        // below the fold.
        val options = listOf(
            Triple(
                // v0.1.132 (Batch 16): the card says "JPEG", not
                // "JPG" — the user: "JPG -> JPEG idhu matu mathita
                // best a irkum". The tag stays "jpg" (the format
                // key) — only the display label changes.
                "jpg", "JPEG",
                "Great quality. Govt forms OK.\nWorks on: Android, iPhone, Windows, web."
            ),
            Triple(
                "png", "PNG",
                "Lossless. Best for graphics. Govt forms OK.\nWorks on: Android, iPhone, Windows, web."
            ),
            Triple(
                "webp", "WebP",
                "25–35% smaller than JPG. NOT Govt forms.\nWorks on: WhatsApp, Instagram, Chrome, web."
            ),
            Triple(
                "gif", "GIF",
                "256 colours. For simple graphics & web.\nWorks on: web, WhatsApp, docs, browsers."
            ),
            Triple(
                "tiff", "TIFF",
                "Print quality. Large files.\nWorks on: desktop only • NOT Android Gallery."
            ),
            Triple(
                "bmp", "BMP",
                "Uncompressed. Very large.\nWorks on: Windows & old apps • NOT for sharing."
            ),
            Triple(
                "avif", "AVIF",
                "Smallest of all. Best per byte.\nWorks on: Android 12+, Chrome • NOT Govt forms."
            )
        )
        if (selectedCardTag == null) selectedCardTag = "jpg"
        // All 7 format cards share ONE screen (v0.1.124): weight
        // cards + compact padding, so nothing scrolls and there is
        // no empty space above Back / Convert.
        // v0.1.203: borderAll — every format box gets a border
        // (unselected = subtle 1dp outline, selected = 2dp teal)
        // so each box is clearly visible (user 2026-11-30).
        buildOptionCards(options, selectedCardTag, onSelect = { tag ->
            selectedCardTag = tag
            renderStep()
        }, weightCards = true, compact = true, borderAll = true)
    }

    /** DP Crop state: the outer area of the DP (v0.1.123).
     *  Color (black) is the default (v0.1.132, user 2026-11-19:
     *  "Default aa Blur ilama Color layer black Default") — the
     *  black colour fills the corners outside the circle (Circle)
     *  or the bands around the fitted photo (Square). This reverses
     *  the v0.1.124 rule (Blur + White default); the user asked
     *  for black explicitly. */
    private var dpBackground = ImageCompressor.DpBackground.COLOR
    private var dpBgColor = 0xFF111827.toInt()
    private var dpCircleIv: ImageView? = null
    private var dpSquareIv: ImageView? = null
    private var dpCircleCaption: TextView? = null
    private var dpSquareCaption: TextView? = null
    // v0.1.260 (audit M-I6): the last rendered DP preview files +
    // bitmaps, tracked so a re-render deletes the old files and
    // recycles the old bitmaps instead of leaking one pair per tap.
    private var dpPreviewCircleFile: File? = null
    private var dpPreviewSquareFile: File? = null
    private var dpCirclePreviewBmp: android.graphics.Bitmap? = null
    private var dpSquarePreviewBmp: android.graphics.Bitmap? = null
    // 2026-12-06 (audit I-H4): generation counter + debounce for
    // the DP previews. Every chip/swatch tap used to spawn a
    // render thread with no cancellation — the LAST-FINISHED
    // render won (not the last tap), and a stale post recycled the
    // bitmap the current render had just displayed ("trying to
    // use a recycled bitmap"). Each render is stamped; a stale
    // post drops its own bitmaps instead of touching the screen.
    private var dpPreviewGen = 0
    private val dpPreviewHandler = Handler(Looper.getMainLooper())
    private var dpPreviewRunnable: Runnable? = null
    private var dpColorRow: LinearLayout? = null
    private val dpBgChips = mutableListOf<TextView>()

    /** DP Crop — the live previews ARE the actions (v0.1.122),
     *  plus the NEW outer-area options (v0.1.123): Color black
     *  (default, v0.1.132), Blur, Transparent. Two LARGE
     *  tappable preview cards side by side — Circle and Square —
     *  each with a bold label and its format underneath. Tapping
     *  either opens the professional adjust step (v0.1.124):
     *  pinch/drag to frame the photo inside the shape, pick the
     *  outer area, then Save. The preview content is the actual
     *  input photo. */
    private fun buildDpCards() {
        // The default is ALWAYS Color + Black (v0.1.132, user
        // 2026-11-19): "Default aa Blur ilama Color layer black
        // Default". This reverses v0.1.124 (Blur + White default).
        dpBackground = ImageCompressor.DpBackground.COLOR
        dpBgColor = 0xFF111827.toInt()
        val container = findViewById<LinearLayout>(R.id.cardsContainer)
        container.removeAllViews()
        container.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        // Previews as big as the screen allows: half the width
        // minus padding and the gap between the two cards.
        val previewSizePx = (resources.displayMetrics.widthPixels / 2 -
            (32 * density).toInt()).coerceAtLeast((120 * density).toInt())
        val ivCircle = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(previewSizePx, previewSizePx)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = checkerboardDrawable()
        }
        val ivSquare = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(previewSizePx, previewSizePx)
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(getColor(R.color.femilaa_outline))
        }
        dpCircleIv = ivCircle
        dpSquareIv = ivSquare
        // One big tappable preview card: the preview itself, a bold
        // label, and the format underneath. Tapping it crops & saves
        // that shape — the preview IS the button.
        fun previewCard(
            iv: ImageView,
            label: String,
            caption: TextView,
            circle: Boolean
        ): View {
            val card = com.google.android.material.card.MaterialCardView(this).apply {
                radius = 16f * density
                cardElevation = 2f * density
                strokeWidth = (2 * density).toInt()
                strokeColor = getColor(R.color.femilaa_teal)
            }
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            inner.addView(iv)
            inner.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
                gravity = Gravity.CENTER
                setPadding(0, (10 * density).toInt(), 0, 0)
            })
            caption.apply {
                textSize = 12f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                gravity = Gravity.CENTER
                setPadding(
                    (8 * density).toInt(), (2 * density).toInt(),
                    (8 * density).toInt(), (12 * density).toInt()
                )
            }
            inner.addView(caption)
            card.addView(inner)
            card.setOnClickListener {
                selectedCardTag = if (circle) "circle" else "square"
                // BOTH shapes open the professional adjust step
                // (v0.1.124): pinch/drag to frame the photo, pick the
                // outer area, then Save. Square used to save
                // immediately — no adjust at all.
                launchDpAdjust(circle)
            }
            return card
        }
        val heading = TextView(this).apply {
            text = "Live preview"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(0, (4 * density).toInt(), 0, (12 * density).toInt())
        }
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val circleCell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = (6 * density).toInt() }
        }
        dpCircleCaption = TextView(this)
        circleCell.addView(
            previewCard(ivCircle, "Circle", dpCircleCaption!!, true)
        )
        val squareCell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = (6 * density).toInt() }
        }
        dpSquareCaption = TextView(this)
        squareCell.addView(
            previewCard(ivSquare, "Square", dpSquareCaption!!, false)
        )
        previewRow.addView(circleCell)
        previewRow.addView(squareCell)
        // --- Outer area (v0.1.123): Blur / Color / Transparent.
        val outerLabel = TextView(this).apply {
            text = "Outer area"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(0, (20 * density).toInt(), 0, (8 * density).toInt())
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            // v0.1.260 (audit M-I4): the three chips are ~376dp wide
            // on a 360dp screen, so Transparent was clipped. The row
            // now lives in a horizontal scroll view (fillViewport, so
            // the chips stay centred when they fit) instead of
            // overflowing off-screen.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        dpBgChips.clear()
        val chipDefs = listOf(
            ImageCompressor.DpBackground.BLUR to "Blur",
            ImageCompressor.DpBackground.COLOR to "Color",
            ImageCompressor.DpBackground.TRANSPARENT to "Transparent"
        )
        for ((bg, label) in chipDefs) {
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(
                    (14 * density).toInt(), (10 * density).toInt(),
                    (14 * density).toInt(), (10 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
            }
            chip.setOnClickListener {
                dpBackground = bg
                updateDpChips()
                renderDpPreviews()
            }
            dpBgChips.add(chip)
            chipsRow.addView(chip)
        }
        // Colour swatches — only shown when Color is picked.
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        dpColorRow = colorRow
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
                renderDpPreviews()
            }
            colorRow.addView(swatch)
        }
        val hint = TextView(this).apply {
            text = "Tap a preview to adjust & save"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        val tip = TextView(this).apply {
            text = "Tip: Circle works best for WhatsApp & Instagram profile photos.\n" +
                "Color is the default outer area — black fills the corners."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(
                (16 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), 0
            )
        }
        container.addView(heading)
        container.addView(previewRow)
        container.addView(outerLabel)
        // v0.1.260 (audit M-I4): chips in a horizontal scroll view
        // so Transparent is never clipped on a 360dp screen.
        container.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(chipsRow)
        })
        container.addView(colorRow)
        container.addView(hint)
        container.addView(tip)
        updateDpChips()
        renderDpPreviews()
    }

    /** Paint the Outer-area chips + colour swatches for the current
     *  selection. The colour row only shows when Color is picked. */
    private fun updateDpChips() {
        val density = resources.displayMetrics.density
        val defs = listOf(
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
        dpColorRow?.visibility =
            if (dpBackground == ImageCompressor.DpBackground.COLOR) View.VISIBLE else View.GONE
        val colorRow = dpColorRow
        if (colorRow != null) {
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
    }

    /** Render both DP previews with the CURRENT outer-area choice.
     *  Captions follow the choice too. */
    /** Debounced entry point for the DP previews (2026-12-06,
     *  audit I-H4): rapid chip/swatch taps wait 120 ms and only
     *  the LAST tap renders — one thread, not one per tap. */
    private fun renderDpPreviews() {
        dpPreviewRunnable?.let { dpPreviewHandler.removeCallbacks(it) }
        val runnable = Runnable { runDpPreviewRender(++dpPreviewGen) }
        dpPreviewRunnable = runnable
        dpPreviewHandler.postDelayed(runnable, 120)
    }

    /** One DP preview render, stamped with its generation. A
     *  stale render (a newer tap already started) drops its own
     *  bitmaps/files in its UI post and never touches the
     *  displayed bitmaps — last-TAPPED wins, and a recycled
     *  bitmap can never be drawn. */
    private fun runDpPreviewRender(gen: Int) {
        val input = inputFile ?: return
        val ivCircle = dpCircleIv
        val ivSquare = dpSquareIv
        // Captions follow the CURRENT choice (this runs on the
        // main thread, so dpBackground cannot change mid-call).
        dpCircleCaption?.text = when (dpBackground) {
            ImageCompressor.DpBackground.BLUR -> "JPG • blurred outside"
            ImageCompressor.DpBackground.COLOR -> "JPG • coloured outside"
            ImageCompressor.DpBackground.TRANSPARENT -> "PNG • transparent outside"
        }
        dpSquareCaption?.text = when (dpBackground) {
            ImageCompressor.DpBackground.BLUR -> "JPG • blurred outside"
            ImageCompressor.DpBackground.COLOR -> "JPG • coloured outside"
            // v0.1.260 (audit M-I4): was "JPG • blurred outside" —
            // Square + Transparent is a PNG with transparent bands
            // (white fill + JPG was the old dpSquare behaviour).
            ImageCompressor.DpBackground.TRANSPARENT -> "PNG • transparent outside"
        }
        // Snapshot the choice for THIS render — the fields may
        // change while the thread runs.
        val bg = dpBackground
        val color = dpBgColor
        Thread {
            try {
                // 2026-12-06 (audit L-1): each render deletes ONLY
                // its OWN files after decoding them. The old code
                // also deleted the PREVIOUS render's files here —
                // while that render could still be writing or
                // decoding them (a newer render's delete racing an
                // older render's write = a dropped preview frame).
                // Deleting them was redundant anyway: every render
                // deletes its own pair right below, so no files
                // pile up.
                val ts = System.currentTimeMillis()
                val circleExt =
                    if (bg == ImageCompressor.DpBackground.TRANSPARENT) "png" else "jpg"
                val circleFile = File(cacheDir, "femilaa_dp_circle_$ts.$circleExt")
                // v0.1.260 (audit M-I4): Square + Transparent is a
                // PNG too (dpSquare saves PNG when transparent),
                // so the extension follows the choice like Circle's.
                val squareExt = circleExt
                val squareFile = File(cacheDir, "femilaa_dp_square_$ts.$squareExt")
                dpPreviewCircleFile = circleFile
                dpPreviewSquareFile = squareFile
                // v0.1.260 (audit M-I6): previews are small (shown
                // at ~1024px max), so the renders are capped at
                // 1024px instead of two full-res renders per tap.
                val circleOk = ImageCompressor.dpCircle(input, circleFile, bg, color, 1024)
                val squareOk = ImageCompressor.dpSquare(input, squareFile, bg, color, 1024)
                // v0.1.260 (audit H10): previews only — decode capped
                // at 1024px, not full-res.
                val circleBmp = if (circleOk) FileUtils.decodeBitmapWithExif(circleFile.absolutePath, 1024) else null
                val squareBmp = if (squareOk) FileUtils.decodeBitmapWithExif(squareFile.absolutePath, 1024) else null
                // The bitmaps are in memory now — the preview files
                // are no longer needed.
                try { circleFile.delete() } catch (_: Throwable) { }
                try { squareFile.delete() } catch (_: Throwable) { }
                // Only clear the tracked files when they are still
                // this render's — a newer render may have replaced
                // them already (2026-12-06, audit I-H4c).
                if (dpPreviewCircleFile == circleFile) dpPreviewCircleFile = null
                if (dpPreviewSquareFile == squareFile) dpPreviewSquareFile = null
                runOnUiThread {
                    // Stale post, or the user left: drop THIS
                    // render's bitmaps (they were never displayed)
                    // and touch nothing on screen.
                    if (gen != dpPreviewGen || !isAlive()) {
                        circleBmp?.let { try { it.recycle() } catch (_: Throwable) { } }
                        squareBmp?.let { try { it.recycle() } catch (_: Throwable) { } }
                        return@runOnUiThread
                    }
                    // Current render only: recycle the bitmap this
                    // render replaces, then display the new one.
                    circleBmp?.let {
                        dpCirclePreviewBmp?.let { old -> try { old.recycle() } catch (_: Throwable) { } }
                        dpCirclePreviewBmp = it
                        ivCircle?.setImageBitmap(it)
                    }
                    squareBmp?.let {
                        dpSquarePreviewBmp?.let { old -> try { old.recycle() } catch (_: Throwable) { } }
                        dpSquarePreviewBmp = it
                        ivSquare?.setImageBitmap(it)
                    }
                }
            } catch (_: Throwable) {
                // Previews are a bonus — the preview cards still work.
            }
        }.start()
    }

    /** C-4 (2026-12-06): image flows run on raw Threads with no
     *  cancellation — a dialog posted after the user left used
     *  to crash with WindowManager$BadTokenException. Same
     *  isAlive() pattern as WhatsAppOptimizeActivity. */
    private fun isAlive(): Boolean = !isDestroyed && !isFinishing

    override fun onDestroy() {
        // 2026-12-06 (audit I-H4): cancel any debounced DP
        // preview that has not run yet.
        dpPreviewRunnable?.let { dpPreviewHandler.removeCallbacks(it) }
        dpPreviewRunnable = null
        // v0.1.260 (audit M-I6): drop any leftover DP preview files
        // and recycle the preview bitmaps on leave.
        try { dpPreviewCircleFile?.delete() } catch (_: Throwable) { }
        try { dpPreviewSquareFile?.delete() } catch (_: Throwable) { }
        dpPreviewCircleFile = null
        dpPreviewSquareFile = null
        dpCirclePreviewBmp?.let { try { it.recycle() } catch (_: Throwable) { } }
        dpSquarePreviewBmp?.let { try { it.recycle() } catch (_: Throwable) { } }
        dpCirclePreviewBmp = null
        dpSquarePreviewBmp = null
        // 2026-12-06 (audit C5): drop the in-use mark on the
        // adopted input — but not on a config change, where the
        // new instance re-marks it first (WhatsApp pattern).
        if (!isChangingConfigurations) {
            inputFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
            // 2026-12-06 (audit L-7): the displayed Smart results
            // too — same pattern (the new instance re-marks them
            // when it re-shows the results screen).
            for (r in smartDisplayed) {
                try { CacheManager.unmarkInUse(r.file) } catch (_: Throwable) { }
            }
        }
        // 2026-12-06 (audit L-7): the WebP cache and the metadata
        // cleaned file are NOT restored after a config change, so
        // they are unmarked on EVERY destroy — otherwise a
        // config-changed session would keep them marked forever
        // (the opposite bug: a file that is never cleaned).
        webpLazyResults?.forEach { r ->
            try { CacheManager.unmarkInUse(r.file) } catch (_: Throwable) { }
        }
        metadataCleanFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
        super.onDestroy()
    }

    /** Open the professional DP adjust step (v0.1.124): pinch/drag
     *  to frame the photo inside the shape, pick the outer area,
     *  then Save. Used for BOTH Circle and Square. */
    private fun launchDpAdjust(circle: Boolean) {
        // 2026-12-06 (audit I-M3): one launch at a time — a
        // double-tap stacked two identical activities. Same
        // launchingTool pattern as the hub (ImageCompressActivity).
        if (launchingTool) return
        val uri = inputUriString ?: return
        val intent = android.content.Intent(this, DpAdjustActivity::class.java)
        intent.putExtra(DpAdjustActivity.EXTRA_IMAGE_URI, uri)
        intent.putExtra(DpAdjustActivity.EXTRA_CIRCLE, circle)
        intent.putExtra(DpAdjustActivity.EXTRA_DP_BG, dpBackground.name)
        intent.putExtra(DpAdjustActivity.EXTRA_DP_COLOR, dpBgColor)
        launchingTool = true
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            launchingTool = false
        }
    }

    /** Open the crop preview with an aspect ratio locked (and
     *  optionally a circle frame for DP Circle). DP Crop passes
     *  its outer-area choice too, so the saved DP keeps it. */
    private fun launchCropActivity(
        aspectW: Int,
        aspectH: Int,
        circle: Boolean,
        dpBackground: ImageCompressor.DpBackground? = null,
        dpBgColor: Int = 0xFFFFFFFF.toInt()
    ) {
        // 2026-12-06 (audit I-M3): one launch at a time — see
        // launchDpAdjust. Cleared in onResume when the launched
        // activity returns.
        if (launchingTool) return
        val uri = inputUriString ?: return
        val intent = android.content.Intent(this, ImageCropActivity::class.java)
        intent.putExtra(ImageCropActivity.EXTRA_IMAGE_URI, uri)
        intent.putExtra(ImageCropActivity.EXTRA_ASPECT_W, aspectW)
        intent.putExtra(ImageCropActivity.EXTRA_ASPECT_H, aspectH)
        intent.putExtra(ImageCropActivity.EXTRA_CIRCLE, circle)
        if (dpBackground != null) {
            intent.putExtra(ImageCropActivity.EXTRA_DP_BG, dpBackground.name)
            intent.putExtra(ImageCropActivity.EXTRA_DP_COLOR, dpBgColor)
        }
        launchingTool = true
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            launchingTool = false
        }
    }

    /** Small light-grey checkerboard tile, repeated — the
     *  professional way to show transparency behind the Circle
     *  DP preview. */
    private fun checkerboardDrawable(): android.graphics.drawable.BitmapDrawable {
        val tile = (8 * resources.displayMetrics.density).toInt().coerceAtLeast(4)
        val bmp = android.graphics.Bitmap.createBitmap(
            tile * 2, tile * 2, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(bmp)
        // Dark: dark checker pair (white/grey would be a light
        // slab behind the DP preview); Light exact.
        val light = android.graphics.Paint().apply {
            color = AppTheme.pick(0xFFFFFFFF.toInt(), 0xFF2A3442.toInt())
        }
        val grey = android.graphics.Paint().apply {
            color = AppTheme.pick(0xFFE8EAED.toInt(), 0xFF1D2632.toInt())
        }
        canvas.drawRect(0f, 0f, (tile * 2).toFloat(), (tile * 2).toFloat(), light)
        canvas.drawRect(0f, 0f, tile.toFloat(), tile.toFloat(), grey)
        canvas.drawRect(
            tile.toFloat(), tile.toFloat(),
            (tile * 2).toFloat(), (tile * 2).toFloat(), grey
        )
        return android.graphics.drawable.BitmapDrawable(resources, bmp).apply {
            setTileModeXY(
                android.graphics.Shader.TileMode.REPEAT,
                android.graphics.Shader.TileMode.REPEAT
            )
        }
    }

    private fun selectedTag(): String? {
        val group = findViewById<RadioGroup>(R.id.rgOptions)
        val checked = group.findViewById<RadioButton>(group.checkedRadioButtonId) ?: return null
        return checked.tag as? String
    }

    /** Leaving the tool asks first — a polished professional dialog:
     *  rounded card, amber warning icon, clear title + message, a
     *  prominent teal "Leave" action and a subtle "Cancel". */
    /** Leave dialog — professional redesign (v0.1.125): the old
     *  one was a big amber "!" with a small text Cancel + teal
     *  Leave right-aligned and lots of empty space. Now: a small
     *  calm teal-tinted "!" next to the title, a short message,
     *  and two EQUAL full-width buttons (Cancel outlined, Leave
     *  filled teal) — compact, balanced, on-brand. Same behaviour:
     *  Cancel stays, Leave discards and exits. */
    private fun attemptLeave() {
        // C-4 (2026-12-06): never post a dialog to a finished activity.
        if (!isAlive()) return
        val density = resources.displayMetrics.density
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = (1 * density).toInt().coerceAtLeast(1)
            strokeColor = com.hakunaa.app.core.AppTheme.liteBorder()
            setCardBackgroundColor(getColor(R.color.femilaa_surface))
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (20 * density).toInt(), (20 * density).toInt(),
                (20 * density).toInt(), (20 * density).toInt()
            )
        }
        // Icon + title on one row — compact, no big warning circle.
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = TextView(this).apply {
            text = "!"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_teal))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(0xFFE0F2F1.toInt()))
            }
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(), (40 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Leave this tool?"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (12 * density).toInt() }
        }
        headerRow.addView(icon)
        headerRow.addView(title)
        val message = TextView(this).apply {
            text = "Your work will be discarded."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        // Two equal buttons, full width — Cancel outlined, Leave filled.
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        val cancelBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Cancel"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_teal))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
            strokeColor = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            strokeWidth = (1 * density).toInt()
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (48 * density).toInt(), 1f
            ).apply { marginEnd = (4 * density).toInt() }
        }
        val leaveBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Leave"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (48 * density).toInt(), 1f
            ).apply { marginStart = (4 * density).toInt() }
        }
        cancelBtn.setOnClickListener { dialog.dismiss() }
        leaveBtn.setOnClickListener { dialog.dismiss(); finish() }
        buttons.addView(cancelBtn)
        buttons.addView(leaveBtn)
        inner.addView(headerRow)
        inner.addView(message)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** "Compressing…" animation (v0.1.124): a spinning progress
     *  indicator + text in the results area while a compress
     *  computes — the screen must NEVER sit empty (WebP took ~1
     *  minute and the screen stayed blank the whole time). */
    private fun showCompressingProgress(title: String = "Compressing…") {
        val container = findViewById<LinearLayout>(R.id.resultsContainer)
        container.removeAllViews()
        container.visibility = View.VISIBLE
        setStatusText("")
        val density = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, (48 * density).toInt(), 0, (48 * density).toInt())
        }
        val spinner = android.widget.ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
        }
        box.addView(spinner)
        box.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        })
        box.addView(TextView(this).apply {
            text = "This can take a moment for large photos"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (6 * density).toInt(), 0, 0)
        })
        container.addView(box)
    }

    private fun hideCompressingProgress() {
        findViewById<LinearLayout>(R.id.resultsContainer).visibility = View.GONE
    }

    /** Smart Compress: try all levels, show every result, user picks one. */
    private fun runSmartCompress() {
        val input = inputFile ?: return
        setStatusText("Working…")
        showCompressingProgress()
        Thread {
            try {
                // ONE ladder only (v0.1.127): the downscale ladder
                // (2048 — the old build's super results). No switch,
                // no second variation — the user asked for the old
                // UI + old function, nothing invented.
                val results = ImageCompressor.compressAllLevels(
                    input, File(cacheDir, "femilaa_smart_${System.currentTimeMillis()}"), 2048)
                runOnUiThread {
                    if (results.isEmpty()) {
                        hideCompressingProgress()
                        // 2026-12-06 (audit I-H6): "Already
                        // optimized" overclaims — Smart tried only
                        // its own ladder (no WebP for a JPEG input
                        // except via Better Compress, no full-res
                        // HD ladder). Name what was tried.
                        setStatusText("No smaller version at these settings — try Better Compress with WebP.")
                    } else {
                        webpLazyResults = null
                        smartResults = results
                        smartTargetShown = false
                        step = 1
                        renderStep()
                        // v0.1.270 (C3): Smart used to filter WebP
                        // results out (allowWebp = false), so a WebP
                        // photo showed an empty screen even though
                        // five smaller WebP versions existed. A WebP
                        // input stays WebP — pass allowWebp = true
                        // for it, like Quality / HD / Target do.
                        // (With this, the "No smaller JPG version"
                        // empty message can no longer fire for a
                        // WebP input — its results now pass the
                        // filter — so no wording change is needed.)
                        showSmartResults(
                            results,
                            allowWebp = ImageCompressor.formatOf(input) == ImageCompressor.Format.WEBP
                        )
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    hideCompressingProgress()
                    setStatusText("Failed — try another image")
                }
            }
        }.start()
    }

    private fun next() {
        val input = inputFile ?: return
        if (mode == MODE_METADATA) {
            // v0.1.203: step 1's button is "Save" (user 2026-11-30).
            // Save the cleaned file ONLY here — never before.
            // After the Saved popup is dismissed, the flow is done.
            if (step == 1) {
                // 2026-12-06 (audit I-H8): the double-tap guard —
                // a double-tap on Save used to publish the cleaned
                // file to Pictures twice.
                if (metadataSaving) return
                metadataSaving = true
                val out = metadataCleanFile
                if (out == null || !out.exists()) {
                    metadataSaving = false
                    finish()
                    return
                }
                // 2026-12-06 (audit L-4): the MediaStore write
                // runs on a worker thread now (mirror
                // saveSmartResult) — it used to block the UI
                // thread. The guard clears on EVERY exit: failure,
                // thrown save, dead activity; on success it clears
                // when the Saved popup is dismissed (then finish(),
                // as before).
                Thread {
                    try {
                        val saved = MediaStoreSaver.save(
                            this, out, MediaStoreSaver.Kind.IMAGE, out.name,
                            ImageCompressor.formatOf(out).mime
                        )
                        runOnUiThread {
                            if (!isAlive()) {
                                metadataSaving = false
                                return@runOnUiThread
                            }
                            if (saved != null) {
                                setStatusText("")
                                SavedDialog.show(
                                    this, out, saved, ImageCompressor.formatOf(out), input,
                                    onDismiss = { metadataSaving = false; finish() }
                                )
                            } else {
                                // Save failed — release the guard so the
                                // user can tap Save again and retry.
                                metadataSaving = false
                                setStatusText("Done, but couldn't save to Pictures — please try again")
                            }
                        }
                    } catch (_: Throwable) {
                        runOnUiThread {
                            metadataSaving = false
                            if (isAlive()) setStatusText("Done, but couldn't save to Pictures — please try again")
                        }
                    }
                }.start()
            }
            return
        }
        if (mode == MODE_SMART) {
            if (step == 1) finish()
            return
        }
        // Compress: 3 buttons — Quality %, Target size (MB/KB),
        // HD Compress (same photo, same size, smaller file).
        // Step 0 is the buttons (Next is hidden there), so nothing
        // to do here.
        if (mode == MODE_COMPRESS && step == 0) return
        if (mode == MODE_COMPRESS && step == 1) {
            when (compressMode) {
                1 -> { /* Quality is picked by tapping a card (Next is hidden there). */ }
                2 -> {
                    val targetBytes = targetSizeBytes()
                    val etTarget = findViewById<android.widget.EditText>(R.id.etTargetSize)
                    if (targetBytes == null || targetBytes <= 0) {
                        setStatusText("Enter a size first (e.g. 500 KB or 2 MB)")
                        return
                    }
                    if (targetBytes >= inputSize) {
                        etTarget.background = searchPillBackground(error = true)
                        setStatusText("Target must be smaller than the original (${com.hakunaa.app.core.FileUtils.formatSize(inputSize)})")
                        return
                    }
                    etTarget.background = searchPillBackground()
                    setStatusText("Checking…")
                    val nextBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
                    nextBtn.isEnabled = false
                    Thread {
                        // Dynamic check: how small can this photo actually go?
                        val minBytes = ImageCompressor.minPossibleSize(input)
                        runOnUiThread {
                            if (targetBytes < minBytes) {
                                nextBtn.isEnabled = true
                                showTooLowWarning(targetBytes, minBytes)
                            } else {
                                runTargetCompress(targetBytes)
                            }
                        }
                    }.start()
                }
                3 -> runHdCompress()
            }
            return
        }
        if (mode == MODE_COMPRESS && step == 2) {
            if (compressMode == 1) {
                // Safety net: Quality must never sit on the resolution
                // step — go straight to the Smart results instead.
                runQualitySmartResults()
                return
            }
            finish()
            return
        }
        if (mode == MODE_COMPRESS && step == 3) {
            finish()
            return
        }
        // Resize Custom: ask for the exact size on the UI thread
        // (a dialog must never be shown from a background thread).
        if (mode == MODE_RESIZE && (selectedCardTag ?: selectedTag())?.startsWith("Custom") == true) {
            showCustomSizeDialog()
            return
        }
        // Resize with nothing chosen is an error, never a silent copy.
        if (mode == MODE_RESIZE && (selectedCardTag ?: selectedTag()) == null) {
            setStatusText("Choose a size first")
            return
        }
        setStatusText("Working…")
        // 2026-12-06 (audit I-H8): the generic Resize / Convert /
        // Fit path never disabled Next while working — unlike
        // HD / Quality / Target, which do — so a double-tap
        // spawned two workers and two timestamped outputs.
        // Re-enabled in every completion branch below.
        val nextBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
        nextBtn.isEnabled = false
        // Set when an AVIF convert fails because this phone has no AVIF encoder.
        var avifUnavailable = false
        // v0.1.364 (M5): honest large-photo outcome of the
        // Convert / Resize / Fit work below.
        var largeOutcome = ImageCompressor.LargeOutcome.FAILED
        Thread {
            try {
                val out = when (mode) {
                    MODE_RESIZE -> {
                        val resolution = selectedCardTag ?: selectedTag()
                        val outFile = File(cacheDir, "femilaa_resized_${System.currentTimeMillis()}.jpg")
                        if (resolution != null) {
                            val dims = resolution.split("x")
                            val w = dims.getOrNull(0)?.toIntOrNull()
                            val h = dims.getOrNull(1)?.toIntOrNull()
                            if (w != null && h != null) {
                                largeOutcome = ImageCompressor
                                    .resizeToOutcome(input, outFile, w, h)
                            }
                        }
                        if (largeOutcome ==
                            ImageCompressor.LargeOutcome.FULL ||
                            largeOutcome ==
                            ImageCompressor.LargeOutcome.REDUCED
                        ) outFile else null
                    }
                    MODE_FIT_SOCIAL -> {
                        val aspect = selectedCardTag ?: selectedTag() ?: "1:1"
                        val parts = aspect.split(":")
                        val w = parts.getOrNull(0)?.toIntOrNull() ?: 1
                        val h = parts.getOrNull(1)?.toIntOrNull() ?: 1
                        val outFile = File(cacheDir, "femilaa_fit_${System.currentTimeMillis()}.jpg")
                        largeOutcome = ImageCompressor
                            .fitToAspectOutcome(input, outFile, w, h)
                        if (largeOutcome ==
                            ImageCompressor.LargeOutcome.FULL ||
                            largeOutcome ==
                            ImageCompressor.LargeOutcome.REDUCED
                        ) outFile else null
                    }
                    MODE_CONVERT -> {
                        val format = when (selectedCardTag ?: selectedTag()) {
                            "png" -> ImageCompressor.Format.PNG
                            "webp" -> ImageCompressor.Format.WEBP
                            "gif" -> ImageCompressor.Format.GIF
                            "tiff" -> ImageCompressor.Format.TIFF
                            "bmp" -> ImageCompressor.Format.BMP
                            "avif" -> ImageCompressor.Format.AVIF
                            else -> ImageCompressor.Format.JPEG
                        }
                        convertFormatUsed = format
                        val outFile = File(
                            cacheDir,
                            "femilaa_converted_${System.currentTimeMillis()}.${format.extension}"
                        )
                        largeOutcome = ImageCompressor
                            .convertFormatOutcome(input, outFile, format)
                        val ok = largeOutcome ==
                            ImageCompressor.LargeOutcome.FULL ||
                            largeOutcome ==
                            ImageCompressor.LargeOutcome.REDUCED
                        if (!ok && format == ImageCompressor.Format.AVIF) avifUnavailable = true
                        if (ok) outFile else null
                    }
                    else -> null
                }
                runOnUiThread {
                    // C-4 (2026-12-06): worker thread finished after
                    // the user left — no preview dialog on a dead activity.
                    if (!isAlive()) return@runOnUiThread
                    // 2026-12-06 (audit I-H8): the work is done —
                    // Next is live again (the preview dialog, when
                    // shown, blocks taps on it anyway).
                    nextBtn.isEnabled = true
                    if (out != null && out.exists()) {
                        val after = out.length()
                        // The saved file gets its REAL MIME type
                        // (v0.1.123 fix — TIFF/AVIF were saved as
                        // "image/jpeg" and Gallery could not open
                        // them). Every save shows the professional
                        // save popup (v0.1.124).
                        val fmt = if (mode == MODE_CONVERT) convertFormatUsed
                        else ImageCompressor.formatOf(out)
                        // Preview BEFORE save (user 2026-11-29):
                        // Resize (and the other single-output tools
                        // here) AUTO-SAVED the moment Next was
                        // tapped. Auto-save is not allowed — show
                        // the result first, and save ONLY when the
                        // user taps Save in the preview. Dismissing
                        // the preview saves nothing.
                        // v0.1.364 (M2): a result BIGGER than the
                        // original is a NORMAL, saveable result
                        // here — Convert's whole purpose is the
                        // format change (PNG -> BMP/TIFF is
                        // uncompressed and legitimately ~3 MB),
                        // and Resize/Fit re-encode at JPEG 90.
                        // The old M-I2 branch deleted it and
                        // offered no Save. It now previews like
                        // any result, with an honest "% bigger"
                        // line (sizeChangeText); saving is still
                        // only on the user's Save tap. Compression
                        // tools keep their never-bigger law —
                        // they never reach this path.
                        setResultText(sizeChangeText(inputSize, after))
                        // v0.1.364 (M5): say plainly when a huge
                        // photo was reduced — never silent.
                        setStatusText(
                            if (largeOutcome ==
                                ImageCompressor.LargeOutcome.REDUCED
                            ) "Reduced size — photo was too large for full size"
                            else ""
                        )
                        val savingPct = if (inputSize > 0) ((1.0 - after.toDouble() / inputSize.toDouble()) * 100.0).toInt() else 0
                        // v0.1.260 (audit M-I2): the label follows the
                        // mode — a Convert result was labelled
                        // "Resized", as was Fit.
                        val resultLabel = when (mode) {
                            MODE_CONVERT -> "Converted"
                            MODE_FIT_SOCIAL -> "Fit"
                            else -> "Resized"
                        }
                        val result = ImageCompressor.LevelResult(
                            label = resultLabel,
                            format = fmt,
                            quality = 0,
                            file = out,
                            size = after,
                            savingPercent = savingPct
                        )
                        FullPreviewDialog(
                            this, input, result, inputSize,
                            ImageCompressor.formatOf(input), inputW, inputH
                        ) {
                            // Save ONLY here — the user tapped Save
                            // in the preview.
                            val saved = MediaStoreSaver.save(
                                this, out, MediaStoreSaver.Kind.IMAGE, out.name, fmt.mime
                            )
                            if (saved != null) showSavedDialog(out, saved, fmt)
                            else setStatusText("Done, but couldn't save to Pictures — please try again")
                        }.show()
                    } else {
                        setStatusText(
                        when {
                            largeOutcome ==
                                ImageCompressor.LargeOutcome.FAILED_TOO_LARGE ->
                                "This photo is too large to save — try a smaller photo"
                            avifUnavailable ->
                                "AVIF isn't available on this phone — try another format"
                            else -> "Failed — try another image"
                        }
                    )
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    nextBtn.isEnabled = true
                    setStatusText("Failed — try another image")
                }
            }
        }.start()
    }

    private var smartResults: List<ImageCompressor.LevelResult> = emptyList()
    private var qualityChoice = 85
    /** The format the Convert flow just saved (for the save popup). */
    private var convertFormatUsed: ImageCompressor.Format = ImageCompressor.Format.JPEG
    /** Compress sub-mode: 0=none, 1=Quality, 2=Target size, 3=HD Compress. */
    private var compressMode = 0

    /** True when the Compress flow is on its final step (Next = Done). */
    private fun isCompressDoneStep(): Boolean = when (compressMode) {
        1 -> step == 3
        2, 3 -> step == 2
        else -> false
    }

    /** The 3 Compress modes as rows that FILL the screen (v0.1.124):
     *  the container takes ALL the space below the big photo, and
     *  the 3 rows share it — so there is never an empty gap before
     *  Back, on any phone. (v0.1.123 made them fixed 64dp rows and
     *  left a huge gap; v0.1.122's full-height cards were too big
     *  and empty.) Each row: a 40dp teal-tint icon circle + title +
     *  subtitle, vertically centred, with a chevron. */
    private fun buildCompressModeCards() {
        val container = findViewById<LinearLayout>(R.id.modeContainer)
        container.removeAllViews()
        // Wrap content (v0.1.125): the photo above is the flexible
        // part and takes the spare height — these rows are a fixed
        // comfortable 88dp each, never stretched, never gapped.
        (container.layoutParams as LinearLayout.LayoutParams).apply {
            height = LinearLayout.LayoutParams.WRAP_CONTENT
            weight = 0f
        }
        val density = resources.displayMetrics.density
        // v0.1.129: a little room BELOW the last row, so its
        // shadow is never clipped — the last box in every list
        // gets the same treatment.
        // v0.1.130: padding alone never worked (clipToPadding
        // defaults to true and cuts the shadow at the card's
        // edge) — clipToPadding=false is the actual fix.
        container.setPadding(0, 0, 0, (8 * density).toInt())
        container.clipToPadding = false
        val gapPx = (8 * density).toInt()
        val modes = listOf(
            Triple(R.drawable.ic_tune, "Quality", "Choose a quality %") to 1,
            Triple(R.drawable.ic_text_resize, "Target size", "Enter MB or KB") to 2,
            Triple(R.drawable.ic_bolt, "HD Compress", "Same photo, same size, smaller file") to 3
        )
        for ((index, entry) in modes.withIndex()) {
            val (info, mode) = entry
            val (icon, title, subtitle) = info
            val card = com.google.android.material.card.MaterialCardView(this).apply {
                radius = 12f * density
                cardElevation = 2f * density
                setCardBackgroundColor(getColor(R.color.femilaa_surface))
                minimumHeight = (72 * density).toInt()
            }
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (16 * density).toInt(), (12 * density).toInt(),
                    (16 * density).toInt(), (12 * density).toInt()
                )
            }
            val iconView = ImageView(this).apply {
                setImageResource(icon)
                setColorFilter(getColor(R.color.femilaa_teal))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(AppTheme.bg(0xFFE0F2F1.toInt()))
                }
                setPadding(
                    (10 * density).toInt(), (10 * density).toInt(),
                    (10 * density).toInt(), (10 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    (40 * density).toInt(), (40 * density).toInt()
                ).apply { marginEnd = (12 * density).toInt() }
            }
            inner.addView(iconView)
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            textCol.addView(TextView(this).apply {
                text = title
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            })
            textCol.addView(TextView(this).apply {
                text = subtitle
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_text_secondary))
            })
            inner.addView(textCol)
            inner.addView(TextView(this).apply {
                text = "›"
                textSize = 24f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_teal))
                gravity = Gravity.CENTER_VERTICAL
                setPadding((8 * density).toInt(), 0, 0, 0)
            })
            card.addView(inner)
            // Fixed comfortable height (v0.1.125): the rows do NOT
            // stretch — the photo above takes the spare space.
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (88 * density).toInt()
            )
            if (index > 0) params.topMargin = gapPx
            card.layoutParams = params
            card.setOnClickListener {
                compressMode = mode
                if (mode == 3) {
                    // HD: straight to the one-tap compress — no size
                    // step, no options (fix 3).
                    runHdCompress()
                } else {
                    step = 1
                    renderStep()
                }
            }
            container.addView(card)
        }
    }

    /** HD Compress: one tap, no options — SAME photo, SAME size,
     *  high quality (JPEG/WebP 95, or 90 when 95 cannot shrink it —
     *  the result card shows the real quality used, so no "100%
     *  quality" claim is made anywhere; v0.1.260, audit L-I2),
     *  just a smaller file. Best of JPEG 95 / WebP 95 at FULL resolution —
     *  no downscale, no blur. After compressing it shows a result
     *  screen (Preview + size info + Save) like the other compress
     *  menus — it NEVER saves silently. */
    private fun runHdCompress() {
        val input = inputFile ?: return
        // 2026-12-06 (audit I-M2): one HD run at a time — the mode
        // cards stay visible for the whole full-res encode, so a
        // double-tap (or a Quality tap mid-run) started two
        // concurrent runs. The cards are also hidden synchronously
        // below, mirroring the Quality path (which hides its picker
        // at runQualitySmartResults). Cleared on every exit path.
        if (hdRunning) return
        hdRunning = true
        setStatusText("Working…")
        findViewById<LinearLayout>(R.id.modeContainer).visibility = View.GONE
        showCompressingProgress()
        val nextBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
        nextBtn.isEnabled = false
        Thread {
            try {
                val base = File(cacheDir, "femilaa_hd_${System.currentTimeMillis()}")
                // HD ladder (v0.1.121 fix): JPEG 95 then 90 at full
                // resolution — 95 alone almost never shrinks a camera
                // photo, which is why HD always said "Already optimized".
                val results = ImageCompressor.compressHd(input, base)
                // v0.1.131 (Batch 15): the HD result shows TWO
                // boxes (JPEG + WebP) instead of one giant box.
                // The companion is the HD ladder (95/90, FULL
                // resolution — HD is never downscaled) in the
                // OTHER format. If the main result could not
                // shrink, the WebP companion is still tried — it
                // may shrink where JPEG could not.
                val companionFormat = if (results.isNotEmpty()) {
                    if (results[0].format == ImageCompressor.Format.WEBP) {
                        ImageCompressor.Format.JPEG
                    } else {
                        ImageCompressor.Format.WEBP
                    }
                } else {
                    ImageCompressor.Format.WEBP
                }
                val companion = ImageCompressor.compressHdCompanion(input, base, companionFormat)
                val allResults = results + companion
                runOnUiThread {
                    nextBtn.isEnabled = true
                    if (allResults.isNotEmpty()) {
                        hdRunning = false
                        webpLazyResults = null
                        // Better Compress for HD uses quality 95.
                        qualityChoice = 95
                        smartResults = allResults
                        step = 2
                        renderStep()
                        setStatusText("HD done — View, then Save")
                        // Result screen (not a silent save): Preview
                        // button + Save selected. allowWebp = true because a
                        // WebP input stays WebP at quality 95.
                        // v0.1.131: 2 normal-size boxes
                        // (fixedSizeCards), and NO "Better Compress
                        // with WebP" button — the WebP box is
                        // already shown directly.
                        showSmartResults(
                            allResults, allowWebp = true,
                            fixedSizeCards = true, showBetterButton = false
                        )
                    } else {
                        // I-M2: the mode cards were hidden above —
                        // renderStep() rebuilds them (step is still
                        // 0 with compressMode 3), instead of leaving
                        // a blank screen with only a status line.
                        hdRunning = false
                        renderStep()
                        // 2026-12-06 (audit I-H6): "Already
                        // optimized — this photo is already small"
                        // overclaims — HD tried only the 95/90
                        // full-res ladder. Say what was tried.
                        setStatusText("No smaller version at full resolution — try Quality at a lower % or WebP")
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    hdRunning = false
                    // I-M2: restore the mode cards, as above.
                    renderStep()
                    nextBtn.isEnabled = true
                    setStatusText("Failed — try another image")
                }
            }
        }.start()
    }

    /** Run the Target-size compress on a background thread. */
    private fun runTargetCompress(targetBytes: Long, fromSmart: Boolean = false) {
        val previousSmartResults = smartResults
        val input = inputFile ?: return
        setStatusText("Working…")
        showCompressingProgress()
        val nextBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
        nextBtn.isEnabled = false
        Thread {
            try {
                val outFile = File(cacheDir, "femilaa_target_${System.currentTimeMillis()}.jpg")
                val result = ImageCompressor.compressToTargetSize(input, outFile, targetBytes)
                // v0.1.131 (Batch 15): the Target result shows TWO
                // boxes (JPEG + WebP) instead of one giant box.
                // The WebP companion is the same target size.
                val webpOut = File(cacheDir, "femilaa_target_webp_${System.currentTimeMillis()}.webp")
                val webpResult = ImageCompressor.compressWebpToTargetSize(input, webpOut, targetBytes)
                runOnUiThread {
                    nextBtn.isEnabled = true
                    if (result != null && result.exists() && result.length() <= targetBytes) {
                        step = if (fromSmart) 1 else 2
                        renderStep()
                        // Result screen (not a silent save): two
                        // clear boxes (JPEG + WebP) + full-screen
                        // Preview + Save.
                        // 2026-12-06 (audit I-H1): the output file
                        // is ALWAYS a JPEG (".jpg", JPEG-encoded) —
                        // the format field must say JPEG, not the
                        // INPUT format. For a PNG/TIFF/BMP/AVIF/GIF
                        // input the old value made showSmartResults
                        // filter this real, valid result out, so the
                        // user saw "No smaller JPG version" with no
                        // Save button — and the preview labelled the
                        // JPEG as "PNG"/"TIFF".
                        val saving = ((inputSize - result.length()) * 100 / inputSize).toInt()
                        // The WebP box only joins if it also
                        // reached the target — otherwise the JPEG
                        // box shows alone (normal size, centred).
                        val shown = mutableListOf(
                            ImageCompressor.LevelResult(
                                "JPEG Target ${FileUtils.formatSize(targetBytes)}",
                                ImageCompressor.Format.JPEG, 0, result, result.length(), saving
                            )
                        )
                        if (webpResult != null && webpResult.size <= targetBytes) {
                            shown.add(webpResult)
                        } else {
                            try { webpOut.delete() } catch (_: Throwable) { }
                        }
                        // v0.1.131: 2 normal-size boxes
                        // (fixedSizeCards), and NO "Better Compress
                        // with WebP" button — the WebP box is
                        // already shown directly.
                        if (fromSmart) {
                            smartResults = shown
                            smartTargetShown = true
                            webpLazyResults = null
                        }
                        showSmartResults(
                            shown, allowWebp = true,
                            fixedSizeCards = true,
                            showBetterButton = fromSmart
                        )
                    } else {
                        hideCompressingProgress()
                        try { outFile.delete() } catch (_: Throwable) { }
                        if (fromSmart && previousSmartResults.isNotEmpty()) {
                            step = 1
                            renderStep()
                            showSmartResults(
                                previousSmartResults, allowWebp = true,
                                fixedSizeCards = smartTargetShown,
                                showBetterButton = true
                            )
                        }
                        setStatusText("Could not reach that size — try a bigger target")
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    hideCompressingProgress()
                    nextBtn.isEnabled = true
                    if (fromSmart && previousSmartResults.isNotEmpty()) {
                        step = 1
                        renderStep()
                        showSmartResults(
                            previousSmartResults, allowWebp = true,
                            fixedSizeCards = smartTargetShown,
                            showBetterButton = true
                        )
                    }
                    setStatusText("Failed — try another image")
                }
            }
        }.start()
    }


    /** Smart results "Target size": same target input +
     *  validation + runTargetCompress as Compress > Target size,
     *  in a popup so Smart results stay behind it. */
    private fun showSmartTargetPopup() {
        val input = inputFile ?: return
        val density = resources.displayMetrics.density
        var unitIsMb = false
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener { dialog.dismiss() }
        }
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = (1 * density).toInt().coerceAtLeast(1)
            strokeColor = com.hakunaa.app.core.AppTheme.liteBorder()
            setCardBackgroundColor(getColor(R.color.femilaa_surface))
            isClickable = true
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (20 * density).toInt())
        }
        inner.addView(TextView(this).apply {
            text = "Target size"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        inner.addView(TextView(this).apply {
            text = "Original is ${FileUtils.formatSize(inputSize)}. Enter a smaller size."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (8 * density).toInt(), 0, (16 * density).toInt())
        })
        val et = android.widget.EditText(this).apply {
            hint = "Enter size (e.g. 500)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = searchPillBackground()
            setTextColor(getColor(R.color.femilaa_text))
            setHintTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding((16 * density).toInt(), (16 * density).toInt(),
                (16 * density).toInt(), (16 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        inner.addView(et)
        val unitRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = searchPillBackground()
            setPadding((4 * density).toInt(), (4 * density).toInt(),
                (4 * density).toInt(), (4 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (56 * density).toInt()
            ).apply { topMargin = (12 * density).toInt() }
        }
        fun unitBtn(label: String): TextView = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val kbBtn = unitBtn("KB")
        val mbBtn = unitBtn("MB")
        fun paintUnits() {
            if (unitIsMb) {
                mbBtn.setBackgroundResource(R.drawable.bg_teal_button)
                mbBtn.setTextColor(getColor(android.R.color.white))
                kbBtn.background = null
                kbBtn.setTextColor(getColor(R.color.femilaa_text_secondary))
            } else {
                kbBtn.setBackgroundResource(R.drawable.bg_teal_button)
                kbBtn.setTextColor(getColor(android.R.color.white))
                mbBtn.background = null
                mbBtn.setTextColor(getColor(R.color.femilaa_text_secondary))
            }
        }
        kbBtn.setOnClickListener { unitIsMb = false; paintUnits() }
        mbBtn.setOnClickListener { unitIsMb = true; paintUnits() }
        paintUnits()
        unitRow.addView(kbBtn)
        unitRow.addView(mbBtn)
        inner.addView(unitRow)
        val error = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#D32F2F"))
            visibility = View.GONE
            setPadding(0, (10 * density).toInt(), 0, 0)
        }
        inner.addView(error)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        val cancelBtn = android.widget.Button(this).apply {
            text = "Cancel"
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setBackgroundResource(android.R.color.transparent)
            setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
        }
        cancelBtn.setOnClickListener { dialog.dismiss() }
        val goBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Compress"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            setPadding((20 * density).toInt(), 0, (20 * density).toInt(), 0)
        }
        goBtn.setOnClickListener {
            val value = et.text.toString().trim().toDoubleOrNull()
            val targetBytes = value?.let {
                (it * if (unitIsMb) 1024 * 1024 else 1024).toLong()
            }
            if (targetBytes == null || targetBytes <= 0) {
                et.background = searchPillBackground(error = true)
                error.text = "Enter a size first (e.g. 500 KB or 2 MB)"
                error.visibility = View.VISIBLE
                return@setOnClickListener
            }
            if (targetBytes >= inputSize) {
                et.background = searchPillBackground(error = true)
                error.text = "Target must be smaller than the original (${FileUtils.formatSize(inputSize)})"
                error.visibility = View.VISIBLE
                return@setOnClickListener
            }
            dialog.dismiss()
            setStatusText("Checking…")
            Thread {
                val minBytes = ImageCompressor.minPossibleSize(input)
                runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    if (targetBytes < minBytes) {
                        showTooLowWarning(targetBytes, minBytes, fromSmart = true)
                    } else {
                        runTargetCompress(targetBytes, fromSmart = true)
                    }
                }
            }.start()
        }
        buttons.addView(cancelBtn)
        buttons.addView(goBtn)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.show()
    }

    /** Target too low: warn FIRST — the photo will look poor.
     *  Smart Target gets the professional teal custom dialog
     *  (same card pattern as the Smart Target popup); the
     *  Compress > Target size warning is unchanged. */
    private fun showTooLowWarning(targetBytes: Long, minBytes: Long, fromSmart: Boolean = false) {
        // C-4 (2026-12-06): called from a worker thread's
        // runOnUiThread — the user may have left by then.
        if (!isAlive()) return
        setStatusText("That size is too low — the photo will look poor.")
        val message = "The smallest this photo can be is " +
            "${FileUtils.formatSize(minBytes)}. A " +
            "${FileUtils.formatSize(targetBytes)} target will look " +
            "very poor. Continue anyway?"
        if (!fromSmart) {
            AppTheme.alertBuilder(this)
                .setTitle("Very low target?")
                .setMessage(message)
                .setPositiveButton("Continue anyway") { _, _ ->
                    runTargetCompress(targetBytes, fromSmart)
                }
                .setNegativeButton("Change target", null)
                .show()
            return
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), 0)
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener { dialog.dismiss() }
        }
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = dp(1).coerceAtLeast(1)
            strokeColor = AppTheme.liteBorder()
            setCardBackgroundColor(getColor(R.color.femilaa_surface))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(20))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "!"
            textSize = 20f
            gravity = Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.femilaa_teal))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        })
        head.addView(TextView(this).apply {
            text = "Very low target?"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(14) }
        })
        inner.addView(head)
        inner.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setLineSpacing(0f, 1.25f)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, dp(14), 0, 0)
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(22), 0, 0)
        }
        val changeBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Change target"
            textSize = 14f
            isAllCaps = false
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_teal))
            backgroundTintList = ColorStateList.valueOf(
                getColor(R.color.femilaa_surface))
            strokeColor = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            strokeWidth = dp(1).coerceAtLeast(1)
            cornerRadius = dp(14)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
        }
        changeBtn.setOnClickListener { dialog.dismiss() }
        val continueBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Continue anyway"
            textSize = 14f
            isAllCaps = false
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(
                getColor(R.color.femilaa_teal))
            cornerRadius = dp(14)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
                .apply { leftMargin = dp(10) }
        }
        continueBtn.setOnClickListener {
            dialog.dismiss()
            runTargetCompress(targetBytes, fromSmart = true)
        }
        buttons.addView(changeBtn)
        buttons.addView(continueBtn)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.show()
    }

    /** Quality % -> Smart results at the SMALL-file downscale
     *  (v0.1.126 — restores the old build): no resolution step,
     *  the chosen quality compresses the downscaled photo, so the
     *  file is small like the old build. Full resolution is HD's
     *  job, not Quality's. */
    private fun runQualitySmartResults() {
        val input = inputFile ?: return
        setStatusText("Working…")
        // v0.1.134 (Batch 18): hide the picker BEFORE showing the
        // progress — showCompressingProgress makes resultsContainer
        // VISIBLE while qualityContainer is still VISIBLE, so the
        // "Compressing…" box appeared ABOVE the 7 quality cards
        // (a mixed screen) for the whole compression — the
        // "unwanted screen" the user reported. Picker → clean
        // spinner → result.
        findViewById<LinearLayout>(R.id.qualityContainer).visibility = View.GONE
        showCompressingProgress()
        val nextBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnNext)
        nextBtn.isEnabled = false
        Thread {
            try {
                val base = File(cacheDir, "femilaa_smart_${System.currentTimeMillis()}")
                val results = ImageCompressor.compressAtQuality(input, base, qualityChoice, 2048)
                // v0.1.131 (Batch 15): the Quality result shows
                // TWO boxes (JPEG + WebP at the chosen quality)
                // instead of one giant box. The companion is the
                // same quality in the OTHER format (same 2048
                // downscale). If the main result could not shrink,
                // the WebP companion is still tried.
                val companionFormat = if (results.isNotEmpty()) {
                    if (results[0].format == ImageCompressor.Format.WEBP) {
                        ImageCompressor.Format.JPEG
                    } else {
                        ImageCompressor.Format.WEBP
                    }
                } else {
                    ImageCompressor.Format.WEBP
                }
                val companion = ImageCompressor.compressAtQualityFormat(
                    input, base, qualityChoice, companionFormat, 2048
                )
                val allResults = results + companion
                runOnUiThread {
                    nextBtn.isEnabled = true
                    if (allResults.isEmpty()) {
                        hideCompressingProgress()
                        // v0.1.134: back to the picker (step is still
                        // 1) instead of a blank screen — the picker
                        // was hidden above, so re-render it.
                        renderStep()
                        // 2026-12-06 (audit I-H6): "Already
                        // optimized" overclaims — Quality tried only
                        // the CHOSEN quality + a same-quality WebP
                        // companion (pick 95% and 60% is never
                        // tried). Name what was tried.
                        setStatusText("No smaller version at this quality — try a lower quality or WebP.")
                    } else {
                        webpLazyResults = null
                        smartResults = allResults
                        step = 3
                        renderStep()
                        // v0.1.131: 2 normal-size boxes
                        // (fixedSizeCards), and NO "Better Compress
                        // with WebP" button — the WebP box is
                        // already shown directly.
                        showSmartResults(
                            allResults, allowWebp = true,
                            fixedSizeCards = true, showBetterButton = false
                        )
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    hideCompressingProgress()
                    nextBtn.isEnabled = true
                    setStatusText("Failed — try another image")
                }
            }
        }.start()
    }

    /** Target size in bytes from the custom input (number + KB/MB toggle). */
    private fun targetSizeBytes(): Long? {
        val text = findViewById<android.widget.EditText>(R.id.etTargetSize).text.toString().trim()
        val value = text.toDoubleOrNull() ?: return null
        return (value * if (targetUnitIsMb) 1024 * 1024 else 1024).toLong()
    }

    /** KB/MB segmented toggle state (KB by default). */
    private var targetUnitIsMb = false

    /** Paint the KB/MB toggle: selected half teal + white, other half grey. */
    private fun updateUnitToggle() {
        val kb = findViewById<TextView>(R.id.tvUnitKb)
        val mb = findViewById<TextView>(R.id.tvUnitMb)
        if (targetUnitIsMb) {
            mb.setBackgroundResource(R.drawable.bg_teal_button)
            mb.setTextColor(getColor(android.R.color.white))
            kb.background = null
            kb.setTextColor(getColor(R.color.femilaa_text_secondary))
        } else {
            kb.setBackgroundResource(R.drawable.bg_teal_button)
            kb.setTextColor(getColor(android.R.color.white))
            mb.background = null
            mb.setTextColor(getColor(R.color.femilaa_text_secondary))
        }
    }

    /** Quality % as professional tappable cards (not a radio list). */
    /** Quality % as SMALL compact rows, one line: "95% - Maximum Quality".
     *  Every row is EXACTLY 48dp tall, full-width, same 16dp side
     *  padding, same 8dp gap, text vertically centred — perfect
     *  alignment and spacing. */
    private fun buildQualityCards() {
        val container = findViewById<LinearLayout>(R.id.qualityContainer)
        container.removeAllViews()
        // Rows share the screen height (v0.1.125): 7 rows fill
        // one screen, no gap below the last one, no scroll.
        (container.layoutParams as LinearLayout.LayoutParams).apply {
            height = 0
            weight = 1f
        }
        val density = resources.displayMetrics.density
        // v0.1.129: a little room BELOW the last row, so its
        // shadow is never clipped — the last box in every list
        // gets the same treatment.
        // v0.1.130: padding alone never worked (clipToPadding
        // defaults to true and cuts the shadow at the card's
        // edge) — clipToPadding=false is the actual fix.
        container.setPadding(0, 0, 0, (8 * density).toInt())
        container.clipToPadding = false
        val gapPx = (8 * density).toInt()
        val rowHeightPx = (48 * density).toInt()
        // v0.1.260 (audit L-I1): sorted high to low, and the 85%
        // row is NOT "Custom quality" — it is a fixed 85% preset
        // with no way to type a custom % (no custom-% input is
        // added; that would be a feature). It shows as just "85%".
        val qualities = listOf(
            95 to "Maximum quality",
            90 to "High quality",
            85 to "",
            80 to "Good quality",
            70 to "Balanced quality",
            60 to "Medium quality",
            50 to "Enough quality"
        )
        for ((index, entry) in qualities.withIndex()) {
            val (quality, label) = entry
            val card = com.google.android.material.card.MaterialCardView(this).apply {
                radius = 12f * density
                cardElevation = 2f * density
                setCardBackgroundColor(getColor(R.color.femilaa_surface))
            }
            val tv = TextView(this).apply {
                // v0.1.260 (audit L-I1): a row with no description
                // shows just "85%" (no trailing " - ").
                text = if (label.isEmpty()) "$quality%" else "$quality% - $label"
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            }
            card.addView(tv)
            // Share the container height (min 48dp per row).
            card.minimumHeight = rowHeightPx
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
            if (index > 0) params.topMargin = gapPx
            card.layoutParams = params
            card.setOnClickListener {
                qualityChoice = quality
                runQualitySmartResults()
            }
            container.addView(card)
        }
    }

    /** Resize Custom: a polished dialog — Width and Height side by
     *  side with a "×" between them, quick-pick chips for common
     *  exam sizes, and a teal Resize action. */
    private fun showCustomSizeDialog() {
        // C-4 (2026-12-06): never post a dialog to a finished activity.
        if (!isAlive()) return
        val density = resources.displayMetrics.density
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = (1 * density).toInt().coerceAtLeast(1)
            strokeColor = com.hakunaa.app.core.AppTheme.liteBorder()
            setCardBackgroundColor(getColor(R.color.femilaa_surface))
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (20 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Custom size"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val hintText = TextView(this).apply {
            // 2026-12-06 (audit I-M2): resize is FIT-INSIDE, not
            // exact — one side may come out smaller. Say so here
            // instead of promising the exact size.
            text = "Enter the size to fit inside — the photo keeps its aspect ratio, so one side may come out smaller."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (8 * density).toInt(), 0, (16 * density).toInt())
        }
        // Width × Height, side by side.
        val sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val etW = android.widget.EditText(this).apply {
            hint = "Width"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(inputW.toString())
            gravity = Gravity.CENTER
            background = searchPillBackground()
            setTextColor(getColor(R.color.femilaa_text))
            setHintTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (16 * density).toInt(), 0, (16 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val times = TextView(this).apply {
            text = "×"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
        }
        val etH = android.widget.EditText(this).apply {
            hint = "Height"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(inputH.toString())
            gravity = Gravity.CENTER
            background = searchPillBackground()
            setTextColor(getColor(R.color.femilaa_text))
            setHintTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (16 * density).toInt(), 0, (16 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        sizeRow.addView(etW)
        sizeRow.addView(times)
        sizeRow.addView(etH)
        // Quick-pick chips for common exam sizes — 2 per row, so a
        // size like "1080×1080" never wraps mid-number (v0.1.122).
        // Each chip has its size on one line and its label below.
        val chipsGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        chipsGrid.addView(TextView(this).apply {
            text = "Common sizes"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, 0, 0, (8 * density).toInt())
        })
        val examSizes = listOf(
            Triple(600, 600, "Passport"),
            Triple(800, 800, "Square"),
            Triple(1080, 1080, "Square"),
            Triple(1080, 1350, "Portrait")
        )
        fun makeChip(w: Int, h: Int, label: String): View {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(getColor(R.color.femilaa_surface))
                    setStroke((1 * density).toInt(), getColor(R.color.femilaa_teal))
                    cornerRadius = 12f * density
                }
                setPadding(
                    (8 * density).toInt(), (10 * density).toInt(),
                    (8 * density).toInt(), (10 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    val m = (4 * density).toInt()
                    marginStart = m
                    marginEnd = m
                }
            }
            chip.addView(TextView(this).apply {
                text = "$w × $h"
                gravity = Gravity.CENTER
                textSize = 13f
                maxLines = 1
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_teal))
            })
            chip.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 11f
                setTextColor(getColor(R.color.femilaa_teal))
                setPadding(0, (2 * density).toInt(), 0, 0)
            })
            chip.setOnClickListener {
                etW.setText(w.toString())
                etH.setText(h.toString())
            }
            return chip
        }
        for (row in examSizes.chunked(2)) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            for ((w, h, label) in row) rowLayout.addView(makeChip(w, h, label))
            chipsGrid.addView(rowLayout)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        val cancelBtn = android.widget.Button(this).apply {
            text = "Cancel"
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setBackgroundResource(android.R.color.transparent)
            setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
        }
        val resizeBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Resize"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            setPadding((20 * density).toInt(), 0, (20 * density).toInt(), 0)
        }
        cancelBtn.setOnClickListener { dialog.dismiss() }
        resizeBtn.setOnClickListener {
            val w = etW.text.toString().toIntOrNull()
            val h = etH.text.toString().toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) {
                // v0.1.260 (audit L-I5): an upper bound — 99999×99999
                // used to fail with a generic "Failed — try again"
                // (OOM swallowed by resizeTo). 8192px per side is
                // already far beyond any phone photo's useful size.
                if (w > 8192 || h > 8192) {
                    Toast.makeText(
                        this, "Width and height must be 8192 or less",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    // Warn when the target is bigger than the photo
                    // in both dimensions: resizeTo never upscales
                    // (v0.1.260), so it stays at its original size.
                    // 2026-12-06 (audit I-M2): inputW/H are now the
                    // EXIF-corrected dims, so the old two-orientation
                    // check (for swapped stored bounds) simplifies
                    // to one comparison.
                    if (w > inputW && h > inputH) {
                        Toast.makeText(
                            this,
                            "Bigger than the photo — it will stay at its original size",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    dialog.dismiss()
                    resizeToCustom(w, h)
                }
            } else {
                Toast.makeText(
                    this, "Enter a valid width and height",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        buttons.addView(cancelBtn)
        buttons.addView(resizeBtn)
        inner.addView(title)
        inner.addView(hintText)
        inner.addView(sizeRow)
        inner.addView(chipsGrid)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** v0.1.364 (M2): honest size-change line for Convert /
     *  Resize / Fit, whose whole purpose can make a file
     *  bigger (PNG → BMP/TIFF). Never a negative "% smaller". */
    private fun sizeChangeText(before: Long, after: Long): String {
        val sizes = "${FileUtils.formatSize(before)} → " +
            FileUtils.formatSize(after)
        return when {
            after < before -> "$sizes (${FileUtils.savedPercent(before, after)})"
            after > before -> {
                val pct = if (before > 0) {
                    ((after.toDouble() / before.toDouble() - 1.0) * 100.0)
                        .toInt()
                } else 0
                "$sizes ($pct% bigger than original)"
            }
            else -> "$sizes (same size)"
        }
    }

    /** Resize to an exact custom size — preview BEFORE save
     *  (user 2026-11-30, v0.1.204 fix): the Custom path used to
     *  call saveSingleResult() directly, so it AUTO-SAVED and
     *  never showed the exact preview. Now it opens the same
     *  FullPreviewDialog as the preset sizes — save ONLY on the
     *  Save tap. */
    private fun resizeToCustom(w: Int, h: Int) {
        val input = inputFile ?: return
        setStatusText("Working…")
        Thread {
            try {
                val outFile = File(cacheDir, "femilaa_resized_${System.currentTimeMillis()}.jpg")
                val outcome = ImageCompressor
                    .resizeToOutcome(input, outFile, w, h)
                val ok = outcome == ImageCompressor.LargeOutcome.FULL ||
                    outcome == ImageCompressor.LargeOutcome.REDUCED
                runOnUiThread {
                    // C-4 (2026-12-06): worker thread finished after
                    // the user left — no preview dialog on a dead activity.
                    if (!isAlive()) return@runOnUiThread
                    if (ok && outFile.exists()) {
                        val after = outFile.length()
                        val fmt = ImageCompressor.formatOf(outFile)
                        // v0.1.364 (M2): a bigger re-encode is a
                        // normal saveable Resize result (honest
                        // "% bigger" line), not deleted with no
                        // Save offered as the old M-I2 branch did.
                        setResultText(sizeChangeText(inputSize, after))
                        setStatusText(
                            if (outcome ==
                                ImageCompressor.LargeOutcome.REDUCED
                            ) "Reduced size — photo was too large for full size"
                            else ""
                        )
                        val savingPct = if (inputSize > 0) ((1.0 - after.toDouble() / inputSize.toDouble()) * 100.0).toInt() else 0
                        val result = ImageCompressor.LevelResult(
                            label = "Resized",
                            format = fmt,
                            quality = 0,
                            file = outFile,
                            size = after,
                            savingPercent = savingPct
                        )
                        FullPreviewDialog(
                            this, input, result, inputSize,
                            ImageCompressor.formatOf(input), inputW, inputH
                        ) {
                            // Save ONLY here — the user tapped Save
                            // in the preview.
                            saveSingleResult(outFile)
                        }.show()
                    } else setStatusText(
                        if (outcome ==
                            ImageCompressor.LargeOutcome.FAILED_TOO_LARGE
                        ) "This photo is too large to save — try a smaller photo"
                        else "Failed — try another image"
                    )
                }
            } catch (_: Throwable) {
                runOnUiThread { setStatusText("Failed — try another image") }
            }
        }.start()
    }

    /** Save one finished file to Pictures/Femilaa and show its sizes. */
    /** Save a single (non-Smart) result to Pictures.
     *  2026-12-06 (LOW): the MediaStore write used to run on the
     *  UI thread (called from the preview dialog's Save tap) — it
     *  now runs on a worker thread; only the dialog/status comes
     *  back to the UI thread. */
    private fun saveSingleResult(outFile: java.io.File) {
        val after = outFile.length()
        Thread {
            val saved = MediaStoreSaver.save(
                this, outFile, MediaStoreSaver.Kind.IMAGE, outFile.name,
                ImageCompressor.formatOf(outFile).mime
            )
            runOnUiThread {
                if (!isAlive()) return@runOnUiThread
                if (saved != null) {
                    setStatusText("")
                    SavedDialog.show(this, outFile, saved, ImageCompressor.formatOf(outFile), inputFile)
                } else {
                    setStatusText("Done, but couldn't save to Pictures — please try again")
                }
                setResultText(sizeChangeText(inputSize, after))
            }
        }.start()
    }

    /** The professional save confirmation — the shared dialog
     *  (see SavedDialog, used on EVERY save since v0.1.124). */
    private fun showSavedDialog(
        outFile: File,
        savedUri: android.net.Uri,
        format: ImageCompressor.Format
    ) {
        SavedDialog.show(this, outFile, savedUri, format, inputFile)
    }

    /** One result as a simple professional card: label + Best badge +
     *  "size • saved N%" on the left, a small View button on the
     *  RIGHT (v0.1.122 — the separate full-width "Preview — full
     *  screen" button is gone; every result shows itself).
     *  Tapping the card SELECTS it ([onSelect]); tapping View
     *  opens the full-screen View + Compare for THAT result
     *  ([onPreview]). Shared by the main results list and the
     *  WebP window. (Per-row SAVE buttons were removed in v0.1.121 —
     *  they made the screen too complex.) */
    private fun buildResultRow(
        r: ImageCompressor.LevelResult,
        showBest: Boolean,
        isSelected: Boolean,
        onPreview: (ImageCompressor.LevelResult) -> Unit,
        onSelect: (ImageCompressor.LevelResult) -> Unit,
        showSmaller: Boolean = false,
        fixedHeightPx: Int? = null,
        topMarginDp: Int = 6,
        // v0.1.131 (Batch 15): when true, the card is a plain
        // container (LinearLayout + GradientDrawable) instead of
        // a MaterialCardView — used ONLY by the WebP window, so
        // its cards render Smart's exact light colour. A
        // MaterialCardView tints darker inside a Dialog (the M3
        // surface-tint / elevation overlay is stronger there),
        // and no source colour can pre-compensate for it (it
        // would need a red value above 255).
        plainCard: Boolean = false,
        // 2026-12-06 (WebP fit fix): when true, the card uses
        // compact text (15/12sp, 6dp vertical padding, 36dp
        // View pill) so it still fits its content at 56–63dp
        // height. Used ONLY by the WebP window when the
        // adaptive height drops below 64dp; Smart keeps the
        // normal sizes (default false).
        compact: Boolean = false
    ): View {
        val density = resources.displayMetrics.density
        // The outer container: MaterialCardView normally (Smart
        // keeps it, untouched); a plain LinearLayout for the WebP
        // window (plainCard), so the card colour is exactly
        // Smart's rendered colour (#ECF3FB unselected, #E0F2F1
        // selected) with no M3 surface tint. Framework elevation
        // 2dp gives the same shadow.
        val card: ViewGroup = if (plainCard) {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(
                        AppTheme.bg(
                            if (isSelected) 0xFFE0F2F1.toInt() else 0xFFECF3FB.toInt()
                        )
                    )
                    if (isSelected) {
                        setStroke((2 * density).toInt(), getColor(R.color.femilaa_teal))
                    }
                }
                elevation = 2f * density
                clipToOutline = true
            }
        } else {
            com.google.android.material.card.MaterialCardView(this).apply {
                radius = 12f * density
                cardElevation = 2f * density
                setCardBackgroundColor(
                    if (isSelected) AppTheme.bg(0xFFE0F2F1.toInt())
                    else getColor(R.color.femilaa_surface)
                )
                strokeWidth = if (isSelected) (2 * density).toInt() else 0
                strokeColor = getColor(R.color.femilaa_teal)
            }
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 2026-12-06 (WebP fit fix): compact cards use 6dp
            // vertical padding (was 8dp) — normal cards unchanged.
            val vPad = (if (compact) 6 else 8) * density
            setPadding(
                (16 * density).toInt(), vPad.toInt(),
                (16 * density).toInt(), vPad.toInt()
            )
        }
        // v0.1.142 (Batch 26): WebP ONLY — the row FILLS the
        // card height so the text AND the View button centre
        // top-to-bottom (the user: "Left side texts lam super..
        // Lite a top Bottom center matu pananum" + "View button
        // um top bottom center venum"). Text stays LEFT-aligned
        // (horizontal) — only the vertical centre changes; the
        // v0.1.139 horizontal centring stays reverted. Smart
        // keeps its WRAP_CONTENT row (top-left text), untouched.
        if (plainCard) {
            inner.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        // v0.1.140 (Batch 24): the v0.1.139 MATCH_PARENT row
        // fill is REVERTED — the user wants the WebP window to
        // clone Smart's screen exactly, and Smart's row is
        // WRAP_CONTENT (text top-left in the card). WebP uses
        // the same row as Smart now.
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val line1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // v0.1.140 (Batch 24): LEFT-aligned, like Smart —
            // the v0.1.139 CENTER gravity is REVERTED (the user:
            // "Smart inu better a irku la... Idhu mari same try
            // panalam la" — clone Smart's screen exactly).
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(this).apply {
            text = r.label
            // 2026-12-06 (WebP fit fix): 15sp on compact cards.
            textSize = if (compact) 15f else 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        line1.addView(label)
        if (showBest) {
            // v0.1.259 (user 2026-12-04: "Best and Small Same style
            // la venum.. 2um same size a nu ensure"): Best and Small
            // are the SAME style AND same size — solid filled rounded
            // pill, white bold text, same minWidth (56dp, fits
            // "Small", the longer word). Best = teal/green.
            val best = TextView(this).apply {
                text = "Best"
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(android.R.color.white))
                gravity = Gravity.CENTER
                minWidth = (56 * density).toInt()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(getColor(R.color.femilaa_teal))
                    cornerRadius = 6f * density
                }
                setPadding((8 * density).toInt(), (3 * density).toInt(), (8 * density).toInt(), (3 * density).toInt())
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = (12 * density).toInt()
            line1.addView(best, lp)
        }
        if (showSmaller) {
            // "Small" — the smallest file (lowest quality). It is
            // NOT "Best" anymore (v0.1.124): Best is the quality +
            // size balanced one. v0.1.259 (user 2026-12-04: "Smaller
            // length a irku.. Small nu vatchukalam"): renamed from
            // "Smaller" to "Small". Same style + same size as Best
            // (solid pill, white text, same minWidth) — blue fill,
            // so colour only differs.
            val smaller = TextView(this).apply {
                text = "Small"
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(android.R.color.white))
                gravity = Gravity.CENTER
                minWidth = (56 * density).toInt()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(AppTheme.bg(0xFF1E88E5.toInt()))
                    cornerRadius = 6f * density
                }
                setPadding((8 * density).toInt(), (3 * density).toInt(), (8 * density).toInt(), (3 * density).toInt())
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = (12 * density).toInt()
            line1.addView(smaller, lp)
        }
        // One clean line, v0.1.123 style (v0.1.125): "size • saved N%"
        // in small secondary text. The v0.1.124 bold-teal saved text
        // wrapped to 2 lines and looked messy — the user prefers
        // this old compact style, so it is back, exactly as it was.
        val line2 = TextView(this).apply {
            text = "${FileUtils.formatSize(r.size)}  •  saved ${r.savingPercent}%"
            // 2026-12-06 (WebP fit fix): 12sp on compact cards.
            textSize = if (compact) 12f else 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            // v0.1.140 (Batch 24): LEFT-aligned, like Smart —
            // the v0.1.139 CENTER gravity is REVERTED.
        }
        textCol.addView(line1)
        textCol.addView(line2)
        inner.addView(textCol)
        // Per-result View, right side — opens the full-screen
        // View + Compare for THIS result.
        // v0.1.134 (Batch 18): in the WebP window (plainCard) the
        // View is a plain TextView pill, NOT a MaterialButton —
        // the dialog's M3 theme tints a MaterialButton dark (the
        // same tint that darkened MaterialCardViews there,
        // v0.1.131), so the WebP View button looked dark next to
        // Smart's white one. Same 13sp teal text, same 1dp teal
        // stroke, same 10dp corners, same 40dp height.
        // v0.1.135 (Batch 19): the pill is WHITE
        // (femilaa_surface) — EXACTLY like Smart's MaterialButton,
        // which is white on Smart's light-blue rendered card
        // (#ECF3FB). v0.1.134 filled the pill with the card's own
        // colour, so the WebP View still looked bluish next to
        // Smart's white one. Smart keeps its MaterialButton,
        // untouched.
        if (plainCard) {
            val pill = TextView(this).apply {
                text = "View"
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_teal))
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(getColor(R.color.femilaa_surface))
                    setStroke((1 * density).toInt(), getColor(R.color.femilaa_teal))
                }
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    // 2026-12-06 (WebP fit fix): 36dp tall on
                    // compact cards (was 40dp).
                    ((if (compact) 36 else 40) * density).toInt()
                ).apply { marginStart = (12 * density).toInt() }
                isClickable = true
            }
            pill.setOnClickListener { onPreview(r) }
            inner.addView(pill)
        } else {
            val previewBtn = com.google.android.material.button.MaterialButton(this).apply {
                text = "View"
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_teal))
                backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
                // v0.1.147 (Batch 31): OLD button + ONLY white
                // background (user, 2026-11-20, approved mockup:
                // "White background matu change, No other
                // changes"). v0.1.146's plain GradientDrawable
                // background turned the buttons SOLID BLUE on the
                // phone — the theme's default primary-blue tint
                // overrode the white drawable — so it is reverted:
                // this is the v0.1.145 button setup byte-for-byte,
                // plus ONLY setBackgroundColor(WHITE), which sets
                // the MaterialShapeDrawable fill directly to opaque
                // white (the tint alone left the fill transparent,
                // so the card colour showed through). Same size,
                // outline, text, position — colour only.
                elevation = 0f
                stateListAnimator = null
                strokeColor = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
                strokeWidth = (1 * density).toInt()
                cornerRadius = (10 * density).toInt()
                setBackgroundColor(getColor(R.color.femilaa_surface))
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (40 * density).toInt()
                ).apply { marginStart = (12 * density).toInt() }
            }
            previewBtn.setOnClickListener { onPreview(r) }
            inner.addView(previewBtn)
        }
        card.addView(inner)
        card.setOnClickListener { onSelect(r) }
        // v0.1.128: the cards SHARE the rows' height by weight, so
        // they fill the screen (no gap above Save) - but NEVER below
        // their content height (minimumHeight), so the last card can
        // never be squeezed like v0.1.127's 5th box. The v0.1.127
        // WRAP_CONTENT cards were measured with the REMAINING space
        // as AT_MOST by LinearLayout, so the last card got a tiny
        // spec and measured short (size line gone, View clipped).
        // v0.1.129: WebP cards are a FIXED normal height
        // (fixedHeightPx) instead of sharing the rows' height —
        // the shared weight stretched 4 cards to ~173dp each.
        // Smart keeps the shared weight (its 5 cards look right).
        val params = if (fixedHeightPx != null) {
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                fixedHeightPx
            )
        } else {
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
        }
        params.topMargin = (topMarginDp * density).toInt()
        card.layoutParams = params
        card.minimumHeight = if (fixedHeightPx != null) {
            minOf((64 * density).toInt(), fixedHeightPx)
        } else {
            (64 * density).toInt()
        }
        return card
    }

    /** The main results list uses the shared row: tapping the card
     *  selects it, Preview opens the full-screen dialog for that
     *  result (and selects it, so "Save selected" matches). "Best"
     *  is the quality + size BALANCED result, "Smaller" is the
     *  smallest file (v0.1.124). */
    private fun buildSmartResultCard(r: ImageCompressor.LevelResult): View {
        val best = ImageCompressor.balancedBest(smartDisplayed)
        val smallest = smartDisplayed.minByOrNull { it.size }
        return buildResultRow(
            // v0.1.132: no Best badge on the 2-box screens
            // (Quality / Target / HD) — Smart only.
            // v0.1.134 (Batch 18): no Smaller badge there either —
            // the user removed it too. NO badges on the 2-box
            // screens; Best/Smaller live ONLY in Smart (and the
            // WebP window, which builds its rows directly, not
            // through here, so its badges are untouched).
            r, !smartHideBestBadge && r == best, r == selectedSmartResult,
            onPreview = { selectSmartResult(it); openFullPreviewFor(it) },
            onSelect = { selectSmartResult(it) },
            showSmaller = !smartHideBestBadge && r == smallest && r != best,
            // v0.1.131: fixed normal height on the 2-box screens
            // (Quality / Target / HD); null = weight-shared (Smart).
            fixedHeightPx = smartFixedCardHeightPx
        )
    }

    /** Rebuild the result cards from [smartDisplayed]. Cards are
     *  WRAP_CONTENT (v0.1.123 style): a card is exactly as tall
     *  as its content, so the size line can NEVER be cut off and
     *  the View button always renders as a proper rounded
     *  rectangle. The v0.1.125/126 weight-1 cards squeezed below
     *  content height on the user's phone and clipped the size
     *  line — that is why v0.1.126 looked 'worst'. */
    private fun refreshSmartRows() {
        val container = findViewById<LinearLayout>(R.id.resultsContainer)
        val rowsContainer = container.findViewWithTag<LinearLayout>("smart_rows")
            ?: return
        rowsContainer.removeAllViews()
        for (r in smartDisplayed) {
            rowsContainer.addView(buildSmartResultCard(r))
        }
    }

    /** Select a Smart result: highlight its card. Saving happens
     *  only via the "Save selected" button (or Save in Preview). */
    private fun selectSmartResult(r: ImageCompressor.LevelResult) {
        selectedSmartResult = r
        refreshSmartRows()
    }

    /** Open the full-screen Preview + Compare dialog for ONE
     *  result (v0.1.121 redesign, v0.1.122: per-result button). */
    private fun openFullPreviewFor(result: ImageCompressor.LevelResult) {
        // C-4 (2026-12-06): never post a dialog to a finished activity.
        if (!isAlive()) return
        val input = inputFile ?: return
        FullPreviewDialog(
            this, input, result, inputSize,
            ImageCompressor.formatOf(input), inputW, inputH
        ) { saveSmartResult(result) }.show()
    }

    /** WebP cards must be EXACTLY the size of the Smart result
     *  cards (v0.1.130). v0.1.129 guessed a fixed 112dp from a
     *  wrong density estimate — Smart's cards are weight-shared
     *  and render at ~90dp on the user's phone, so 112dp looked
     *  "very very worst". A hardcoded dp can never match a
     *  weight-shared height across densities, so measure the
     *  Smart card that is already on screen (the WebP window
     *  only opens from a results screen, so the list is laid
     *  out). HD shows a single card that fills the whole list —
     *  for that case estimate what 5 cards would be from the
     *  rows container's own height. Fallback 88dp. */
    private fun measureSmartCardHeightPx(): Int {
        val density = resources.displayMetrics.density
        val fallback = (88 * density).toInt()
        val rows = findViewById<LinearLayout>(R.id.resultsContainer)
            ?.findViewWithTag<LinearLayout>("smart_rows") ?: return fallback
        val n = smartDisplayed.size
        if (n >= 2) {
            val h = rows.getChildAt(0)?.height ?: 0
            if (h > 0) return h
        }
        val rowsH = rows.height
        if (rowsH > 0) {
            val est = (rowsH - (8 * density).toInt() - 5 * (6 * density).toInt()) / 5
            if (est > 0) return est
        }
        return fallback
    }

    /** "Better Compress with WebP" — a full-screen window
     *  (v0.1.122, renamed v0.1.123) that explains WebP and shows
     *  its results there, instead of appending WebP rows inline
     *  on the result screen.
     *
     *  The window (v0.1.124): the picked photo's details, big and
     *  clear at the top (name, size, format, resolution), then
     *  professional WebP details (what WebP is, where it works
     *  and where it does NOT, and the balanced pick once
     *  computed), then MULTIPLE WebP results (95 / 85 / 70 / 60)
     *  as the same cards as the main screen (per-result Preview
     *  on the right), and a Save button pinned at the bottom.
     *  While WebP computes, a "Compressing WebP…" animation
     *  shows — never an empty screen. WebP is computed LAZILY
     *  on a background thread and cached ([webpLazyResults]). */
    private fun showWebpWindow() {
        val input = inputFile ?: return
        val density = resources.displayMetrics.density
        // v0.1.146 (Batch 30): NO Dialog any more — a Dialog
        // window NEVER painted the status bar white on the
        // phone (v0.1.143 transparent, v0.1.144 flag +
        // transparent + activity white, v0.1.145 opaque white
        // ALL failed; the bar stayed theme grey #F6F7F9).
        // The window is now a full-screen overlay View inside
        // THIS activity's content, so the activity's own
        // StatusBar.setup (proven white on Smart) controls
        // the bar and the top is full white, exactly like
        // Smart. Same layout, same content, same behaviour —
        // only the container changed. If a stale overlay is
        // somehow still up, drop it first.
        dismissWebpWindow()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // v0.1.143 (Batch 27): UNIFORM WHITE like Smart —
            // the user saw this window's status bar blackish
            // while Smart's is a professional clean white, and
            // rejected a white strip standing out from grey
            // content ("Color Different theriya kootathu top
            // la. Same smart mari"). So the whole window is ONE
            // seamless white: root AND window background are
            // both femilaa_surface white (was femilaa_background
            // #F6F7F9), and the status bar is transparent below
            // (see window setup before show()). The Batch 26
            // Results-header white fill is now the same white,
            // so it blends in — no boundary at the top.
            setBackgroundColor(getColor(R.color.femilaa_surface))
            // v0.1.146 (Batch 30): the overlay is modal like
            // the old Dialog was — touches on it must NOT leak
            // through to the Smart screen underneath.
            isClickable = true
            // v0.1.138 (Batch 22): FULL-SCREEN like Smart — the
            // floating dialog (WRAP_CONTENT, v0.1.137) was the
            // visible difference the user kept seeing (user:
            // "Smart mari nottuthu..."). Smart is a full-screen
            // activity; this window is now full-screen too (same
            // pattern as FullPreviewDialog: MATCH_PARENT window
            // + MATCH_PARENT root). The dialog's decor applies
            // the system insets, so the content sits below the
            // status bar and above the nav bar, like the
            // preview dialog.
            // v0.1.146 (Batch 30): FrameLayout params — the
            // parent is now android.R.id.content (a
            // FrameLayout), not a dialog window.
            layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        // Top bar: X + title.
        // 2026-12-06 (WebP fit fix): 4dp vertical padding (was
        // 8dp) — part of compacting this window so all 5 WebP
        // results fit on one fixed screen, no scroll.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (4 * density).toInt(), (4 * density).toInt(),
                (16 * density).toInt(), (4 * density).toInt()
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
        close.setOnClickListener { dismissWebpWindow() }
        val title = TextView(this).apply {
            text = "Better Compress with WebP"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding((12 * density).toInt(), 0, 0, 0)
        }
        topBar.addView(close)
        topBar.addView(title)
        root.addView(topBar)
        // Content — NOT a ScrollView (v0.1.125), and the rows
        // area is a plain LinearLayout, so it NEVER scrolls:
        // the cards must fit by height, not by scrolling.
        // 2026-12-06 (WebP fit fix): that is exactly what broke
        // — v0.1.140 made the cards FIXED height
        // (measureSmartCardHeightPx(), ~108dp on the user's
        // phone), so 4 cards needed ~470dp in a ~330dp rows
        // area and the 4th card was cut off, unreachable. The
        // fix is adaptive card height (see refreshWebpRows)
        // plus a compacted header, so all 5 possible results
        // fit on one fixed screen.
        // v0.1.138 (Batch 22): weight-fill again — the window is
        // FULL-SCREEN now, so this container takes ALL remaining
        // height between the top bar and the Save bar, exactly
        // like Smart's content area (v0.1.125). v0.1.137 made it
        // WRAP_CONTENT to shrink the floating dialog to its
        // content; the floating dialog itself is gone now.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            // v0.1.137 fold-in: bottom padding 0 — the rows
            // container already leaves 8dp below the last card
            // (shadow room, v0.1.130), so 16dp more here would
            // make the gap above Save looser than Smart's tight
            // 8dp. Gap below the last card is now 8dp, like Smart.
            // 2026-12-06 (WebP fit fix): top padding 4dp (was
            // 8dp) — compacting this window only.
            setPadding(
                (16 * density).toInt(), (4 * density).toInt(),
                (16 * density).toInt(), 0
            )
            // v0.1.130: let card shadows draw into the padding —
            // clipToPadding=true (default) cuts the last card's
            // shadow at its edge (the v0.1.129 failure).
            clipToPadding = false
        }
        // Image details (v0.1.124): the picked photo's details,
        // big and clear at the top — name, size, format,
        // resolution.
        // v0.1.140 (Batch 24): NO card — Smart's file info is a
        // plain thumbnail + text on the background (user: "Smart
        // inu better a irku la... Idhu mari same try panalam
        // la"). The v0.1.134 plain-container card is gone; this
        // is a plain wrapper now, exactly like Smart's row.
        val imageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        // 2026-12-06 (WebP fit fix): compact file row — thumb
        // 48dp (was 64dp), padding 8dp (was 12dp). This window
        // only; Smart's row is untouched.
        val imageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (8 * density).toInt(), (8 * density).toInt(),
                (8 * density).toInt(), (8 * density).toInt()
            )
        }
        val webpThumb = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(getColor(R.color.femilaa_outline))
                cornerRadius = 8f * density
            }
            clipToOutline = true
        }
        inputFile?.let {
            // v0.1.260 (audit H10): thumbnail — decode capped at
            // 512px, not full-res.
            FileUtils.decodeBitmapWithExif(it.absolutePath, 512)?.let { bmp -> webpThumb.setImageBitmap(bmp) }
        }
        imageRow.addView(webpThumb)
        val webpImageText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = (12 * density).toInt() }
        }
        webpImageText.addView(TextView(this).apply {
            text = inputName
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        webpImageText.addView(TextView(this).apply {
            text = "${FileUtils.formatSize(inputSize)} • ${ImageCompressor.formatOf(input).name}\n${inputW} × ${inputH} px"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (4 * density).toInt(), 0, 0)
        })
        imageRow.addView(webpImageText)
        imageCard.addView(imageRow)
        content.addView(imageCard)

        // "Original → Best" summary (v0.1.128, Batch 12): more
        // details at the top, as the user asked. Set once the
        // WebP results arrive (the Best is only known then).
        // v0.1.136 (Batch 20): CENTRED, like Smart's status line
        // (tvStatus has gravity=center in the layout) — the WebP
        // summary was left-aligned, so the window's text never
        // looked like Smart's.
        val webpSummary = TextView(this).apply {
            text = ""
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            // v0.1.141 (Batch 25): 14dp — a little extra space
            // below the file info, like the approved mockup.
            // 2026-12-06 (WebP fit fix): 8dp — compacting.
            setPadding(0, (8 * density).toInt(), 0, 0)
            visibility = View.GONE
        }
        content.addView(webpSummary)
        // ONE box explaining WebP a little (v0.1.129, Batch 13):
        // the result cards are normal size now, so the WebP facts
        // get their own card instead of a bare line. Same facts as
        // the old line — nothing new invented.
        // v0.1.134 (Batch 18): plain container, not a
        // MaterialCardView — same dialog-tint reason as the image
        // card above; same #ECF3FB as the result cards.
        val webpInfoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(AppTheme.bg(0xFFECF3FB.toInt()))
            }
            elevation = 2f * density
            clipToOutline = true
        }
        // 2026-12-06 (WebP fit fix): compact explain box —
        // inner padding 8dp (was 12dp), title 13sp (was 14sp),
        // sub 12sp (was 13sp). This window only.
        val webpInfoInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (16 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), (8 * density).toInt()
            )
        }
        // v0.1.136 (Batch 20): the explain-box text is CENTRED,
        // like Smart's centred status lines — the user asked for
        // the WebP window's text centred like Smart's.
        webpInfoInner.addView(TextView(this).apply {
            text = "WebP — smaller files, same quality"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })
        webpInfoInner.addView(TextView(this).apply {
            text = "25–35% smaller than JPG  •  NOT for Govt forms"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, (3 * density).toInt(), 0, 0)
        })
        webpInfoCard.addView(webpInfoInner)
        val webpInfoParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        // v0.1.141 (Batch 25): 16dp — a little extra space below
        // the summary, like the approved mockup.
        // 2026-12-06 (WebP fit fix): 10dp — compacting.
        webpInfoParams.topMargin = (10 * density).toInt()
        content.addView(webpInfoCard, webpInfoParams)
        // "Compressing WebP…" animation (v0.1.124) — never an empty
        // screen while WebP computes (it can take ~1 minute on a
        // large photo).
        val progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, (32 * density).toInt(), 0, (16 * density).toInt())
        }
        progressBox.addView(android.widget.ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
        })
        progressBox.addView(TextView(this).apply {
            text = "Compressing WebP…"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        })
        progressBox.addView(TextView(this).apply {
            text = "Large photos can take up to a minute"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (6 * density).toInt(), 0, 0)
        })
        content.addView(progressBox)
        val status = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(0, (16 * density).toInt(), 0, 0)
            visibility = View.GONE
        }
        content.addView(status)
        // "Results" section heading (v0.1.140, Batch 24) —
        // EXACTLY like Smart's (same 14sp bold text, same 2dp
        // padding). Hidden until the WebP results arrive, like
        // the rows themselves.
        val webpResultsLabel = TextView(this).apply {
            text = "Results"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            // v0.1.142 (Batch 26): WHITE fill above the first
            // card (the user: "Top la Card ku mela space irku
            // la adha.. Normal a irka mari white potu fill, just
            // white fill okva?"). ONLY this Results header area
            // — below the status bar, which is perfect and must
            // NOT be disturbed (user, 08:13 IST); the window /
            // status-bar background is untouched. Bottom padding
            // 13dp runs the white right up to the first card
            // (whose top margin is 0, see refreshWebpRows).
            setBackgroundColor(getColor(R.color.femilaa_surface))
            // v0.1.141 (Batch 25): 10dp above — a little extra
            // space below the explain box, like the mockup.
            // 2026-12-06 (WebP fit fix): 6dp above / 6dp below
            // (was 10dp / 13dp) — compacting.
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
            visibility = View.GONE
        }
        content.addView(webpResultsLabel)
        // v0.1.141 (Batch 25): FIVE fixed compact cards now
        // (WebP 75% added), so the gap below the last card is
        // smaller than v0.1.140's 4-card gap — exactly the
        // user-approved mockup layout. Still no stretching.
        // 2026-12-06 (WebP fit fix): the v0.1.142 claim below
        // ("the last card can never be clipped") was WRONG —
        // with fixed ~108dp cards the 4th card WAS clipped on
        // the user's phone (37981.jpg, 2026-12-06). The cards
        // are now ADAPTIVE height (see refreshWebpRows): they
        // measure the rows area after layout and share it, so
        // all 5 possible results fit on one fixed screen.
        val rowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            // v0.1.130: room below the last card + clipToPadding
            // =false, so the last card's shadow can actually draw
            // (v0.1.129's padding-only fix on the main screen never
            // worked — clipToPadding defaults to true and cuts the
            // shadow at the card's edge).
            // 2026-12-06 (WebP fit fix): 8dp below the last card
            // (was 16dp) — compacting.
            setPadding(0, 0, 0, (8 * density).toInt())
            clipToPadding = false
        }
        content.addView(rowsContainer)
        root.addView(content)
        // Bottom bar: Save selected (enabled once a result is picked).
        // v0.1.137 fold-in: top padding 0 — the gap above Save is
        // already exactly Smart's 8dp (rows container bottom
        // padding); 8dp more here would loosen it.
        // v0.1.142 (Batch 26): Save sits ~32dp above the bottom
        // edge (was ~52dp) — a LITTLE MORE DOWN than v0.1.141
        // (the user: "Save Button inu lite aa keela"), but still
        // a little up from the very edge, NOT flush to the bottom.
        // 2026-12-06 (WebP fit fix): 16dp above the bottom edge
        // (was 32dp) — compacting, so the rows area is taller.
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((16 * density).toInt(), 0, (16 * density).toInt(), (16 * density).toInt())
        }
        val saveBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Save selected"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (56 * density).toInt()
            )
        }
        bottomBar.addView(saveBtn)
        root.addView(bottomBar)
        // v0.1.146 (Batch 30): attach the overlay to the
        // activity's own content — full-screen, on top of the
        // Smart screen. The activity window (StatusBar.setup:
        // transparent bar + white content behind it, proven
        // white on Smart) paints the status bar, so the top
        // is full white like Smart. NO dialog window, NO
        // flags, NO statusBarColor here at all — the three
        // failed dialog approaches are gone for good.
        // The root takes the status bar inset as padding
        // (same pattern as StatusBar.setup), so the top bar
        // sits below the status bar and Save above the nav
        // bar, while the white background runs seamlessly
        // behind the bar: one uniform white from the very
        // top. WebP window only — no other screen's status
        // bar is touched.
        root.fitsSystemWindows = true
        val contentParent = findViewById<ViewGroup>(android.R.id.content)
        contentParent.addView(root)
        webpOverlayRoot = root
        ViewCompat.requestApplyInsets(root)
        // This window's own selection (independent of the main list).
        var selectedWebp: ImageCompressor.LevelResult? = null
        var webpRows: List<ImageCompressor.LevelResult> = emptyList()
        // 2026-12-06 (WebP fit fix): the adaptive card height,
        // computed once from the rows area after layout (see
        // refreshWebpRows) and reused on selection re-renders.
        var webpCardHeightPx: Int? = null
        fun refreshWebpRows() {
            rowsContainer.removeAllViews()
            val best = ImageCompressor.balancedBest(webpRows)
            val smallest = webpRows.minByOrNull { it.size }
            // 2026-12-06 (WebP fit fix): ADAPTIVE card height.
            // The old code passed measureSmartCardHeightPx()
            // (~108dp on the user's phone, measured from Smart's
            // 3 weight-shared cards), so 4 cards needed
            // 4×108 + 3×11 + 16 = 481dp in a ~330dp rows area —
            // the 4th card was cut off and unreachable (no
            // ScrollView anywhere in this window). Now the cards
            // share the rows area the container REALLY has
            // (measured after layout): height = (rowsH − 8dp
            // bottom padding − 8dp gaps) / count, clamped to
            // 56–88dp. 88dp keeps the 4-card screen full; 56dp
            // keeps the 5-card screen fitting even on short
            // phones. Below 64dp the cards use compact text.
            // Fits whenever the rows area is ≥ 320dp (5 cards
            // at the 56dp floor) — i.e. screens ≥ ~634dp of
            // available height; below that, 5 results would
            // need scrolling, which this window deliberately
            // has none of.
            val rowsH = rowsContainer.height
            val gapPx = (8 * density).toInt()
            if (rowsH > 0 && webpRows.isNotEmpty()) {
                webpCardHeightPx = ((rowsH - (8 * density).toInt() - (webpRows.size - 1) * gapPx) / webpRows.size)
                    .coerceIn((56 * density).toInt(), (88 * density).toInt())
            }
            val cardHPx = webpCardHeightPx ?: (64 * density).toInt()
            val compactCards = cardHPx < (64 * density).toInt()
            // 2026-12-06 (WebP fit fix): the v0.1.140 fixed
            // Smart-height cards are gone here — they were the
            // bug (see the adaptive height above). The "Results"
            // heading shows with the rows.
            webpResultsLabel.visibility = View.VISIBLE
            for ((index, r) in webpRows.withIndex()) {
                val card = buildResultRow(
                    r, r == best, r == selectedWebp,
                    onPreview = {
                        selectedWebp = it
                        refreshWebpRows()
                        saveBtn.isEnabled = true
                        openFullPreviewFor(it)
                    },
                    onSelect = {
                        selectedWebp = it
                        refreshWebpRows()
                        saveBtn.isEnabled = true
                    },
                    showSmaller = r == smallest && r != best,
                    // 2026-12-06 (WebP fit fix): adaptive height
                    // (see above) instead of the old fixed
                    // measureSmartCardHeightPx(); 8dp gaps
                    // (was 11dp); compact text below 64dp.
                    fixedHeightPx = cardHPx,
                    topMarginDp = if (index == 0) 0 else 8,
                    // Plain container (no MaterialCardView tint),
                    // so the WebP cards are Smart's exact light
                    // colour instead of the darker dialog tint.
                    plainCard = true,
                    compact = compactCards
                )
                rowsContainer.addView(card)
            }
        }
        saveBtn.setOnClickListener {
            selectedWebp?.let {
                // 2026-12-06 (audit I-M1): same shared save guard
                // as the main results screen.
                smartSaveButton = saveBtn
                dismissWebpWindow()
                saveSmartResult(it)
            }
        }
        // 2026-12-06 (audit L-11): stamp this run — a later open
        // or dismiss bumps webpGeneration, and the posts below
        // drop their writes then (the stale thread used to write
        // into the detached old overlay's views).
        val webpGen = ++webpGeneration
        Thread {
            try {
                val results = webpLazyResults ?: ImageCompressor.compressWebpLevels(
                    input,
                    File(cacheDir, "femilaa_webp_${System.currentTimeMillis()}")
                ).also { computed ->
                    webpLazyResults = computed
                    // 2026-12-06 (audit L-7): the WebP results are
                    // live files — mark them in-use; unmarked in
                    // onDestroy.
                    for (r in computed) {
                        try { CacheManager.markInUse(r.file) } catch (_: Throwable) { }
                    }
                }
                runOnUiThread {
                    if (webpGen != webpGeneration) return@runOnUiThread
                    progressBox.visibility = View.GONE
                    if (results.isEmpty()) {
                        status.text = "WebP couldn't shrink this photo further."
                        status.visibility = View.VISIBLE
                    } else {
                        status.text = ""
                        status.visibility = View.GONE
                        webpRows = results.sortedBy { it.size }
                        val best = ImageCompressor.balancedBest(webpRows)
                        selectedWebp = best
                        best?.let {
                            webpSummary.text = "Original ${FileUtils.formatSize(inputSize)} → Best ${FileUtils.formatSize(it.size)} • saved ${it.savingPercent}%"
                            webpSummary.visibility = View.VISIBLE
                        }
                        saveBtn.isEnabled = true
                        // 2026-12-06 (WebP fit fix): the Results
                        // label must be VISIBLE before measuring,
                        // and the rows must be built AFTER the
                        // next layout pass — refreshWebpRows
                        // measures rowsContainer.height, which is
                        // only final once the summary + label are
                        // laid out (progressBox is GONE now). A
                        // direct call here would measure the stale
                        // loading height and size the cards wrong.
                        webpResultsLabel.visibility = View.VISIBLE
                        rowsContainer.post { refreshWebpRows() }
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    // 2026-12-06 (audit L-11): same generation
                    // guard as the success post above.
                    if (webpGen != webpGeneration) return@runOnUiThread
                    progressBox.visibility = View.GONE
                    status.text = "WebP check failed — try again"
                    status.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    /** Smart results — SIMPLE and professional (v0.1.121 redesign,
     *  v0.1.122: per-result Preview, Better Compress in its own
     *  window; v0.1.123: the button is pinned just above the
     *  bottom Back/Done buttons, NOT inside the scrolling list;
     *  v0.1.124: NO summary header — it pushed Save into scroll —
     *  and Save is pinned in its own bar):
     *  JPG ONLY by default — WebP lives in the "Better Compress
     *  with WebP" window. Layout: simple selectable result cards
     *  each with its own Preview button on the right, and a
     *  full-width teal "Save selected" button pinned above
     *  Back/Done. The HD result screen also carries its own
     *  one-line explanation, with HD Compress — nowhere else.
     *  [allowWebp] is true only for the HD result screen, whose
     *  single result may be WebP (a WebP input stays WebP at
     *  quality 95). */
    /** Status / result lines take NO space when empty (v0.1.128):
     *  they are GONE instead of an empty visible line, so there is
     *  never dead white space above the pinned Save button - on
     *  every result screen, not just Smart. */
    private fun setStatusText(text: String) {
        val v = findViewById<TextView>(R.id.tvStatus)
        v.text = text
        v.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun setResultText(text: String) {
        val v = findViewById<TextView>(R.id.tvResult)
        v.text = text
        // v0.1.260 (audit M-I2): the bigger-than-original branch
        // colours this line red — every normal result resets it.
        v.setTextColor(getColor(R.color.femilaa_text))
        v.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showSmartResults(
        results: List<ImageCompressor.LevelResult>,
        allowWebp: Boolean = false,
        // v0.1.131 (Batch 15): when true, the result cards are a
        // FIXED normal height (Smart's ~88dp) and centred — NOT
        // weight-stretched. Used by Quality / Target / HD, which
        // show only 1–2 results: a single weight-shared card
        // stretched into one giant box ("very very worst").
        // Smart (5 results) keeps the weight-shared cards.
        fixedSizeCards: Boolean = false,
        // v0.1.131 (Batch 15): when false, the bottom "Better
        // Compress with WebP" button is hidden. Used by Quality /
        // Target / HD — the WebP box is already shown directly,
        // so the button is not needed there. Smart keeps it.
        showBetterButton: Boolean = true
    ) {
        val container = findViewById<LinearLayout>(R.id.resultsContainer)
        container.removeAllViews()
        // Fill the content area (v0.1.125): the results list takes
        // ALL remaining height — the cards share it by weight, so
        // nothing is cut off and there is no empty gap.
        (container.layoutParams as LinearLayout.LayoutParams).apply {
            height = 0
            weight = 1f
        }
        // A stale "Working…" never lingers under the results.
        setStatusText("")
        setResultText("")
        val density = resources.displayMetrics.density
        // JPG only — the old `else results` fallback (which showed
        // WebP rows by default) is gone on purpose. (HD passes
        // allowWebp = true for its single result.)
        smartDisplayed = results
            .filter {
                it.format == ImageCompressor.Format.JPEG ||
                    (allowWebp && it.format == ImageCompressor.Format.WEBP)
            }
            .sortedBy { it.size }
            .toMutableList()
        // v0.1.132 (Batch 16): on the 2-box screens (Quality /
        // Target / HD) JPEG is FIRST — the user's preference
        // ("Jpeg ku tha preference.. WebP 2nd than") — and the
        // "Best" badge is hidden there ("Best label theva ila..
        // Smart la matu pothum"). Only the display order and the
        // default selection change; the compression and the saved
        // sizes are untouched. Smart keeps smallest-first + Best.
        if (fixedSizeCards) {
            smartDisplayed.sortBy {
                if (it.format == ImageCompressor.Format.JPEG) 0 else 1
            }
        }
        smartHideBestBadge = fixedSizeCards
        // 2026-12-06 (audit L-7): the displayed results are live
        // files — mark them in-use so a cache clear (Files tab)
        // cannot delete a result while its screen is up. Unmarked
        // in onDestroy (kept across a config change — the new
        // instance re-marks them when it re-shows the results).
        // Marking is idempotent, so re-showing is safe.
        for (r in smartDisplayed) {
            try { CacheManager.markInUse(r.file) } catch (_: Throwable) { }
        }
        // Default selection is the BALANCED Best (v0.1.124) — not
        // the smallest — except on the 2-box screens, where the
        // JPEG box is the preferred (default selected) one.
        selectedSmartResult = if (fixedSizeCards) {
            smartDisplayed.firstOrNull {
                it.format == ImageCompressor.Format.JPEG
            } ?: ImageCompressor.balancedBest(smartDisplayed)
        } else {
            ImageCompressor.balancedBest(smartDisplayed)
        }
        // v0.1.131: the fixed card height for the 2-box screens
        // (Quality / Target / HD). Smart's measured card height
        // (~88dp fallback when the list is not laid out yet) —
        // the same normal size the WebP window uses.
        smartFixedCardHeightPx = if (fixedSizeCards) measureSmartCardHeightPx() else null

        if (smartDisplayed.isEmpty()) {
            container.addView(TextView(this).apply {
                // 2026-12-06 (audit I-H6): the old text claimed
                // no smaller JPG exists — Smart never tried WebP
                // for a JPEG input except via Better Compress.
                text = "No smaller version at these settings — try Better Compress with WebP."
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(16, 16, 16, 8)
            })
        } else {
            // (v0.1.124) The "Original → Best • saved %" summary
            // header is REMOVED — the top image details already show
            // the original, and each result card shows its own saved
            // size/%. The header only ate space and pushed Save into
            // scroll.
            // HD's own explanation, WITH the HD result — HD
            // guidance lives on the HD screen, nowhere else.
            if (mode == MODE_COMPRESS && compressMode == 3) {
                container.addView(TextView(this).apply {
                    text = "HD — same photo, same size. " +
                        "Only the file got smaller."
                    textSize = 13f
                    setTextColor(getColor(R.color.femilaa_text_secondary))
                    setPadding(0, (12 * density).toInt(), 0, 0)
                })
            }

            // "Results" section heading, then the selectable cards
            // (each with its own Preview button on the right).
            val rowsLabel = TextView(this).apply {
                text = "Results"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
                setPadding(0, (2 * density).toInt(), 0, (2 * density).toInt())
            }
            container.addView(rowsLabel)
            // Selectable result cards (v0.1.127): WRAP_CONTENT, so
            // a card is exactly as tall as its content — never cut
            // off. The rows container fills the rest of the list.
            val rowsContainer = LinearLayout(this).apply {
                tag = "smart_rows"
                orientation = LinearLayout.VERTICAL
                // v0.1.131: fixed-size cards (Quality / Target /
                // HD) are centred as a group, not stretched — a
                // weight-shared container would make 1–2 cards
                // giant. Smart keeps the default (top) gravity.
                gravity = if (fixedSizeCards) Gravity.CENTER_VERTICAL else Gravity.TOP
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
                // v0.1.129: a little room BELOW the last card, so
                // its shadow is never clipped (the last box always
                // had a broken shadow) — and a little space above
                // Save, not zero, not the big gap of before.
                // v0.1.130: the padding alone NEVER worked —
                // clipToPadding defaults to true, which clips every
                // child's shadow to the padding box, so the last
                // card's shadow (falling into this bottom padding)
                // was cut at the card's edge on the phone.
                // clipToPadding=false is the actual fix.
                setPadding(0, 0, 0, (8 * density).toInt())
                clipToPadding = false
            }
            container.addView(rowsContainer)
            refreshSmartRows()
        }

        // Prominent teal "Save selected" — PINNED just above the
        // bottom Back/Done buttons (v0.1.124), in its own bar below
        // the scrolling results, NOT inside the list: it must never
        // go into scroll. Bold 16sp text on the full-width 56dp
        // button so it reads as the screen's primary action.
        val saveBar = findViewById<LinearLayout>(R.id.saveBar)
        saveBar.removeAllViews()
        if (smartDisplayed.isNotEmpty()) {
            val saveBtn = com.google.android.material.button.MaterialButton(this).apply {
                text = "Save selected"
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(android.R.color.white))
                backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
                cornerRadius = (12 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (56 * density).toInt()
                )
            }
            saveBtn.setOnClickListener {
                // 2026-12-06 (audit I-M1): remember the button for
                // the shared save guard (saveSmartResult disables
                // it while saving and re-enables it when the Saved
                // popup is dismissed); the flag itself blocks the
                // double-tap even before the button state lands.
                smartSaveButton = saveBtn
                selectedSmartResult?.let { saveSmartResult(it) }
            }
            saveBar.addView(saveBtn)
            saveBar.visibility = View.VISIBLE
        } else {
            saveBar.visibility = View.GONE
        }

        // "Better Compress with WebP" sits just above the bottom
        // Back/Done buttons (v0.1.123) — pinned in its own bar
        // below the scrolling results, NOT inside the list. It is
        // the secondary action; the list stays light. Tapping it
        // opens the WebP window (see showWebpWindow()).
        // v0.1.131: the Better button is hidden on the 2-box
        // screens (Quality / Target / HD) — showBetterButton is
        // false there, because the WebP box is already shown
        // directly and the button is not needed.
        val showMore = ((mode == MODE_COMPRESS && (compressMode == 1 || compressMode == 3)) ||
            mode == MODE_SMART) && showBetterButton
        val bar = findViewById<LinearLayout>(R.id.betterCompressBar)
        bar.removeAllViews()
        if (showMore) {
            fun outlineBtn(label: String): com.google.android.material.button.MaterialButton =
                com.google.android.material.button.MaterialButton(this).apply {
                    text = label
                    setTextColor(getColor(R.color.femilaa_teal))
                    backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
                    strokeColor = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
                    strokeWidth = (2 * density).toInt()
                    cornerRadius = (12 * density).toInt()
                }
            if (mode == MODE_SMART) {
                // Smart only: split row — Better WebP | Target size.
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (56 * density).toInt()
                    )
                }
                val webpBtn = outlineBtn("Compress with WebP").apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        .apply { marginEnd = (4 * density).toInt() }
                }
                webpBtn.setOnClickListener { showWebpWindow() }
                val targetBtn = outlineBtn("Target Size (KB)").apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                        .apply { marginStart = (4 * density).toInt() }
                }
                targetBtn.setOnClickListener { showSmartTargetPopup() }
                row.addView(webpBtn)
                row.addView(targetBtn)
                bar.addView(row)
            } else {
                val moreBtn = outlineBtn("Better Compress with WebP").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (56 * density).toInt()
                    )
                }
                moreBtn.setOnClickListener { showWebpWindow() }
                bar.addView(moreBtn)
            }
            bar.visibility = View.VISIBLE
        } else {
            bar.visibility = View.GONE
        }
    }

    /** Read every bit of this image's metadata (EXIF via the
     *  framework android.media.ExifInterface — no new dependency). */
    private fun readMetadata(): List<Pair<String, String>> {
        val file = inputFile ?: return emptyList()
        val rows = mutableListOf<Pair<String, String>>()
        rows.add("File" to inputName.ifEmpty { file.name })
        rows.add("Format" to ImageCompressor.formatOf(file).name)
        rows.add("Size" to FileUtils.formatSize(inputSize))
        rows.add("Dimensions" to "${inputW} x ${inputH} px")
        try {
            val exif = android.media.ExifInterface(file.absolutePath)
            val dt = exif.getAttribute(android.media.ExifInterface.TAG_DATETIME)
            rows.add("Date taken" to (dt ?: "Not present"))
            val make = exif.getAttribute(android.media.ExifInterface.TAG_MAKE)
            val model = exif.getAttribute(android.media.ExifInterface.TAG_MODEL)
            val camera = listOfNotNull(make, model).joinToString(" ").ifEmpty { "Not present" }
            rows.add("Camera" to camera)
            val latLong = FloatArray(2)
            val hasGps = exif.getLatLong(latLong)
            rows.add(
                "Location" to if (hasGps) "${latLong[0]}, ${latLong[1]}" else "Not present"
            )
            val orient = exif.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION, -1
            )
            // v0.1.260 (audit L-I3): show a friendly label, not the
            // raw EXIF int (6 = "Rotated 90°", not "6").
            val orientLabel = when (orient) {
                1 -> "Normal"
                2 -> "Mirrored"
                3 -> "Rotated 180°"
                4 -> "Mirrored, rotated 180°"
                5 -> "Mirrored, rotated 90°"
                6 -> "Rotated 90°"
                7 -> "Mirrored, rotated 270°"
                8 -> "Rotated 270°"
                else -> "Not present"
            }
            rows.add("Orientation" to orientLabel)
            val iso = exif.getAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS)
            rows.add("ISO" to (iso ?: "Not present"))
        } catch (_: Throwable) {
            rows.add("Details" to "Could not read")
        }
        return rows
    }

    private fun addMetadataRow(container: LinearLayout, label: String, value: String) {
        val density = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        }
        val tvLabel = TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val tvValue = TextView(this).apply {
            text = value
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        row.addView(tvLabel)
        row.addView(tvValue)
        container.addView(row)
    }

    /** Step 0: show ALL the image's metadata + a Remove button. */
    private fun buildMetadataRows() {
        val container = findViewById<LinearLayout>(R.id.metadataContainer)
        container.removeAllViews()
        container.visibility = View.VISIBLE
        if (metadataBefore.isEmpty()) metadataBefore = readMetadata()
        for ((label, value) in metadataBefore) addMetadataRow(container, label, value)
        val density = resources.displayMetrics.density
        val removeBtn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Remove metadata"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = (16 * density).toInt()
            layoutParams = lp
        }
        removeBtn.setOnClickListener { doRemoveMetadata() }
        container.addView(removeBtn)
    }

    /** Strip the metadata, then show the Before/After view. */
    private fun doRemoveMetadata() {
        val input = inputFile ?: return
        setStatusText("Removing metadata…")
        Thread {
            try {
                val removed = mutableListOf<String>()
                var orientationKept = false
                for ((label, value) in metadataBefore) {
                    // v0.1.260 (audit L-I3): Orientation "Normal"
                    // (EXIF 1) is nothing to remove — it is not
                    // counted, even though the strip drops the tag.
                    if (label == "Orientation" && value == "Normal") continue
                    if (value != "Not present" && label in listOf(
                            "Date taken", "Camera", "Location", "ISO", "Orientation"
                        )
                    ) {
                        // 2026-12-06 (audit I-M1): the strip
                        // DELIBERATELY keeps the orientation tag
                        // (a minimal EXIF segment) so the photo
                        // still displays upright — it is NOT
                        // removed, so it must not be listed as
                        // removed. Record that it was kept instead.
                        if (label == "Orientation") {
                            orientationKept = true
                            continue
                        }
                        removed.add(label)
                    }
                }
                // 2026-12-06 (audit I-M6): name the output with
                // the ACTUAL written format's extension. JPEG / PNG
                // / WebP are byte-preserving streams, so the output
                // format IS the input format and the extension is
                // unchanged. TIFF / BMP / AVIF / GIF fall back to a
                // re-encode that always writes JPEG (PNG only when
                // the input is PNG — and PNG streams) — a stripped
                // TIFF named .tif would be JPEG bytes under a TIFF
                // name, which Gallery refuses. So non-streaming
                // formats get .jpg. (The old code used the input
                // extension for every format.)
                val inputFormat = ImageCompressor.formatOf(input)
                val ext = if (inputFormat == ImageCompressor.Format.JPEG ||
                    inputFormat == ImageCompressor.Format.PNG ||
                    inputFormat == ImageCompressor.Format.WEBP
                ) inputFormat.extension else ImageCompressor.Format.JPEG.extension
                val out = File(cacheDir, "femilaa_clean_${System.currentTimeMillis()}.$ext")
                val ok = ImageCompressor.stripMetadata(input, out)
                runOnUiThread {
                    if (ok && out.exists()) {
                        metadataRemovedList = removed
                        metadataOrientationKept = orientationKept
                        // NO auto-save (user 2026-11-30): the cleaned
                        // file waits in cache until the user taps
                        // Save on the Before/After screen. The
                        // bottom button there is "Save", not "Done".
                        // 2026-12-06 (audit L-7): mark it in-use
                        // (it exists: ok && out.exists() above) and
                        // unmark any file it replaces, so a replaced
                        // cleaned file is not marked forever.
                        val oldClean = metadataCleanFile
                        if (oldClean != null && oldClean != out) {
                            try { CacheManager.unmarkInUse(oldClean) } catch (_: Throwable) { }
                        }
                        metadataCleanFile = out
                        try { CacheManager.markInUse(out) } catch (_: Throwable) { }
                        setStatusText("")
                        setResultText("${FileUtils.formatSize(inputSize)} → ${FileUtils.formatSize(out.length())}")
                        step = 1
                        renderStep()
                    } else {
                        setStatusText("Failed — try another image")
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread { setStatusText("Failed — try another image") }
            }
        }.start()
    }

    /** Step 1: Before/After — what the photo had, what was removed. */
    private fun buildMetadataAfterRows() {
        val container = findViewById<LinearLayout>(R.id.metadataContainer)
        container.removeAllViews()
        container.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val beforeTitle = TextView(this).apply {
            text = "Before"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        container.addView(beforeTitle)
        for ((label, value) in metadataBefore) addMetadataRow(container, label, value)
        val afterTitle = TextView(this).apply {
            text = "After — removed"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(0, (16 * density).toInt(), 0, (4 * density).toInt())
        }
        container.addView(afterTitle)
        if (metadataRemovedList.isEmpty()) {
            val none = TextView(this).apply {
                text = "Nothing to remove — this photo had no location, camera or date info."
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text_secondary))
            }
            container.addView(none)
        } else {
            for (item in metadataRemovedList) {
                val row = TextView(this).apply {
                    text = "✓ $item removed"
                    textSize = 14f
                    setTextColor(getColor(R.color.femilaa_success))
                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                }
                container.addView(row)
            }
            val note = TextView(this).apply {
                text = "The saved copy has no location, camera or date info."
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(0, (8 * density).toInt(), 0, 0)
            }
            container.addView(note)
        }
        // 2026-12-06 (audit I-M1): the strip keeps the orientation
        // tag on purpose — say so, instead of claiming it was
        // removed (the old After screen printed
        // "✓ Orientation removed" for every rotated photo).
        if (metadataOrientationKept) {
            val kept = TextView(this).apply {
                text = "Orientation kept so the photo still displays upright"
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(0, (8 * density).toInt(), 0, 0)
            }
            container.addView(kept)
        }
    }

    /** Save a Smart / Quality / HD / Target result to Pictures.
     *  2026-12-06 (LOW): the MediaStore write used to run on the
     *  UI thread — it now runs on a worker thread; only the
     *  dialog/status comes back to the UI thread. */
    private fun saveSmartResult(r: ImageCompressor.LevelResult) {
        // 2026-12-06 (audit I-M1): one Save only — the guard
        // lives HERE, in the shared function, so all three call
        // sites are covered (the results "Save selected", the WebP
        // window's "Save selected", and the FullPreviewDialog Save
        // — which already disables its own button). A rapid second
        // tap used to spawn a second worker thread and publish the
        // same result to Pictures twice.
        if (smartSaving) return
        smartSaving = true
        smartSaveButton?.isEnabled = false
        Thread {
            try {
                val saved = MediaStoreSaver.save(
                    this, r.file, MediaStoreSaver.Kind.IMAGE, r.file.name,
                    ImageCompressor.formatOf(r.file).mime
                )
                runOnUiThread {
                    if (!isAlive()) {
                        // The activity is gone — the new instance
                        // (if any) has a fresh flag. Never leave
                        // this instance's flag set.
                        clearSmartSaving()
                        return@runOnUiThread
                    }
                    if (saved != null) {
                        // Professional Saved popup on EVERY save (v0.1.124) —
                        // not just Convert. The guard clears ONLY when
                        // the popup is dismissed — a second tap while
                        // it is up must not save again.
                        setStatusText("")
                        SavedDialog.show(
                            this, r.file, saved, ImageCompressor.formatOf(r.file), inputFile,
                            onDismiss = { clearSmartSaving() }
                        )
                    } else {
                        clearSmartSaving()
                        setStatusText("Done, but couldn't save to Pictures — please try again")
                    }
                    setResultText("${FileUtils.formatSize(inputSize)} → ${FileUtils.formatSize(r.size)} (${r.savingPercent}% smaller)")
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    clearSmartSaving()
                    if (isAlive()) setStatusText("Done, but couldn't save to Pictures — please try again")
                }
            }
        }.start()
    }

    /** Release the I-M1 save guard (and re-enable the Save button
     *  that started the save, if it is still on screen). Called on
     *  EVERY exit path of saveSmartResult — success (dialog
     *  dismiss), failure, dead activity, thrown save. */
    private fun clearSmartSaving() {
        smartSaving = false
        smartSaveButton?.isEnabled = true
        smartSaveButton = null
    }
}
