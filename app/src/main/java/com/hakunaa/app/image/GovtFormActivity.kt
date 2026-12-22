package com.hakunaa.app.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.StatusBar
import java.io.File
import kotlin.concurrent.thread

/**
 * Govt Form Resize (new Image tool, user idea 2026-12-15):
 * government / exam forms ask an exact requirement — width x
 * height in px / cm / mm, file size between min and max KB,
 * JPG or PNG. Pick a photo or signature, type the requirement
 * exactly as the form says, get exactly that file.
 *
 * Photo = centre crop, no stretch. Signature = tight ink crop,
 * white background clean, no stretch, nothing cut.
 * Result is previewed with its exact px / KB / format and
 * saved ONLY on Save (unsaved result stays in cache), same
 * pattern as every other tool.
 */
class GovtFormActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "extra_image_uri"
    }

    private var mode = GovtFormEngine.Mode.PHOTO
    private var unit = GovtFormEngine.Unit.PX
    private var format = GovtFormEngine.OutFormat.JPG

    private var inputFile: File? = null
    private var inputName = ""
    private var inputW = 0
    private var inputH = 0
    private var inputSize = 0L

    private var resultFile: File? = null
    private var resultSaved = false
    private var busy = false

    // v0.1.350: pick loading is async (IO thread) with a
    // generation guard — rapid picks, Back and destroy can
    // never let a stale load commit over a newer one.
    private var pickGeneration = 0
    private var loadingPick = false
    private var pickProgressDialog: android.app.Dialog? = null
    private val pickProgressHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private var pickProgressRunnable: Runnable? = null

    // Views kept for state refresh.
    private lateinit var photoTab: TextView
    private lateinit var signTab: TextView
    private lateinit var widthInput: EditText
    private lateinit var heightInput: EditText
    private lateinit var minKbInput: EditText
    private lateinit var maxKbInput: EditText
    private lateinit var dpiInput: EditText
    private lateinit var unitPx: TextView
    private lateinit var unitCm: TextView
    private lateinit var unitMm: TextView
    private lateinit var jpgBtn: TextView
    private lateinit var pngBtn: TextView
    private lateinit var exactOutputLine: TextView
    private lateinit var resizeBtn: TextView
    private lateinit var resultCard: LinearLayout
    private lateinit var resultThumb: ImageView
    private lateinit var resultInfo: TextView
    private lateinit var resultNote: TextView
    private lateinit var saveBtn: TextView
    private lateinit var cropView: GovtCropView
    private var previewBmp: Bitmap? = null
    // v0.1.356 (H5): result preview bitmap, decoded capped
    // on the worker thread (see startResize/showResult).
    private var resultThumbBmp: Bitmap? = null
    private var cleanWhite = false
    private lateinit var signStyleRow: LinearLayout
    private lateinit var originalTab: TextView
    private lateinit var cleanTab: TextView
    private lateinit var kbBtn: TextView
    private lateinit var mbBtn: TextView
    private lateinit var editRoot: LinearLayout
    private lateinit var resultRoot: LinearLayout
    private var sizeInMb = false

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onPicked(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = buildScreen()
        setContentView(root)
        StatusBar.setup(this, !AppTheme.isDark(this))
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { backStep() }
        })
        applyPreset(GovtFormEngine.Mode.PHOTO)
        refresh()
        // Intro Pick Image already picked (like every other
        // tool) — open directly with the image loaded in
        // crop. No second Pick inside the tool.
        if (savedInstanceState == null) {
            intent.getStringExtra(EXTRA_IMAGE_URI)?.let { onPicked(Uri.parse(it)) }
        }
    }

    // ------------------------------------------------------------------
    // Screen (code-built, Light + Dark at source, teal identity)
    // ------------------------------------------------------------------

    private fun buildScreen(): View {
        // ONE screen, no scroll: crop flexes by weight,
        // inputs/buttons always visible. Keyboard (adjustResize)
        // shrinks the flexible crop, never the controls.
        val page = AppTheme.page(Color.parseColor("#F4F8F7"))
        val frame = FrameLayout(this).apply { setBackgroundColor(page) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(14))
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        editRoot = col
        frame.addView(col)

        // Header: back + title + subtitle.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "‹"
            textSize = 30f
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { backStep() }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(40))
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titles.addView(TextView(this).apply {
            text = "Govt Form Resize"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        titles.addView(TextView(this).apply {
            text = "Exact size for government forms"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        })
        header.addView(titles)
        col.addView(header)

        // Photo / Signature segmented.
        val toggle = segmentedRow(dp(12))
        photoTab = segment("Photo", 38) { applyPreset(GovtFormEngine.Mode.PHOTO); refresh() }
            .apply { textSize = 14f }
        signTab = segment("Signature", 38) {
            applyPreset(GovtFormEngine.Mode.SIGNATURE); refresh()
        }.apply { textSize = 14f }
        toggle.addView(photoTab); toggle.addView(signTab)
        col.addView(toggle)
        // Crop label.
        val cropHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        cropHead.addView(TextView(this).apply {
            text = "Adjust crop"
            textSize = 15f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        col.addView(cropHead)

        cropView = GovtCropView(this).apply {
            background = rounded(AppTheme.bg(Color.parseColor("#EFF8F4")), 14, AppTheme.liteBorder())
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) }
        }
        col.addView(cropView)

        // Requirement row 1: Width | Height | px/cm/mm segmented.
        widthInput = numberInput(decimal = true)
        heightInput = numberInput(decimal = true)
        val unitSeg = segmentedRow(0)
        unitPx = segment("px", 40) { switchUnit(GovtFormEngine.Unit.PX) }
        unitCm = segment("cm", 40) { switchUnit(GovtFormEngine.Unit.CM) }
        unitMm = segment("mm", 40) { switchUnit(GovtFormEngine.Unit.MM) }
        unitSeg.addView(unitPx); unitSeg.addView(unitCm); unitSeg.addView(unitMm)
        col.addView(fieldRow(
            listOf("Width" to widthInput, "Height" to heightInput),
            "Unit" to unitSeg, dp(12)
        ))

        // Requirement row 2: Min | Max | KB/MB segmented.
        minKbInput = numberInput(decimal = true)
        maxKbInput = numberInput(decimal = true)
        val sizeSeg = segmentedRow(0)
        kbBtn = segment("KB", 40) { switchSizeUnit(false) }
        mbBtn = segment("MB", 40) { switchSizeUnit(true) }
        sizeSeg.addView(kbBtn); sizeSeg.addView(mbBtn)
        col.addView(fieldRow(
            listOf("Min size" to minKbInput, "Max size" to maxKbInput),
            "Size unit" to sizeSeg, dp(12)
        ))

        // Row 3: Format segmented | DPI (optional), equal halves
        // with labels on the same baseline as the rows above.
        val fmtSeg = segmentedRow(0)
        jpgBtn = segment("JPG", 40) { format = GovtFormEngine.OutFormat.JPG; refresh() }
        pngBtn = segment("PNG", 40) { format = GovtFormEngine.OutFormat.PNG; refresh() }
        fmtSeg.addView(jpgBtn); fmtSeg.addView(pngBtn)
        dpiInput = numberInput(decimal = false)
        val formatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        val formatCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        formatCol.addView(label("Format"))
        fmtSeg.layoutParams = LinearLayout.LayoutParams(-1, dp(46)).apply {
            topMargin = dp(4)
        }
        formatCol.addView(fmtSeg)
        formatRow.addView(formatCol)
        val dpiCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(10)
            }
        }
        dpiCol.addView(label("DPI (optional)"))
        dpiInput.layoutParams = LinearLayout.LayoutParams(-1, dp(46)).apply {
            topMargin = dp(4)
        }
        dpiCol.addView(dpiInput)
        formatRow.addView(dpiCol)
        col.addView(formatRow)

        // Exact output summary line below Format/DPI (live).
        // Fixed height; crop flex absorbs it — still no scroll.
        exactOutputLine = TextView(this).apply {
            textSize = 13f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_teal))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            background = rounded(AppTheme.bg(Color.parseColor("#DFF3F1")), 12, 0)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        col.addView(exactOutputLine)

        // Bottom row: Back + Resize, equal width/height.
        // Back uses the same backStep() as the header/system
        // back (unsaved-result confirm included).
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        bottomRow.addView(pill("Back", filled = false) { backStep() }.apply {
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(5)
            }
        })
        resizeBtn = pill("Resize", filled = true) { startResize() }.apply {
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(5)
            }
        }
        bottomRow.addView(resizeBtn)
        col.addView(bottomRow)

        // ---- Result next screen (hidden until Resize) ----
        resultRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(14))
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
        }
        val rHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rHeader.addView(TextView(this).apply {
            text = "‹"; textSize = 30f
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER; isClickable = true
            setOnClickListener { backToEdit() }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(44))
        })
        val rTitles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        rTitles.addView(TextView(this).apply {
            text = "Result"; textSize = 24f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        rTitles.addView(TextView(this).apply {
            text = "Exact size ready — Save to keep it"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        })
        rHeader.addView(rTitles)
        resultRoot.addView(rHeader)

        resultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(12) }
        }
        resultThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(AppTheme.bg(Color.parseColor("#EFF8F4")), 12, 0)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        resultCard.addView(resultThumb)
        resultInfo = TextView(this).apply {
            textSize = 16f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        resultCard.addView(resultInfo)
        resultNote = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
        }
        resultCard.addView(resultNote)
        resultRoot.addView(resultCard)

        // Signature style lives ONLY on Result (Original default);
        // switching re-runs the exact resize in place.
        signStyleRow = segmentedRow(dp(12)).apply { visibility = View.GONE }
        originalTab = segment("Original", 42) {
            if (cleanWhite) { cleanWhite = false; refresh(); startResize(fromResult = true) }
        }
        cleanTab = segment("Clean White", 42) {
            if (!cleanWhite) { cleanWhite = true; refresh(); startResize(fromResult = true) }
        }
        signStyleRow.addView(originalTab); signStyleRow.addView(cleanTab)
        resultRoot.addView(signStyleRow)

        saveBtn = pill("Save", filled = true) { saveResult() }.apply {
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(-1, dp(54)).apply { topMargin = dp(12) }
        }
        resultRoot.addView(saveBtn)
        resultRoot.addView(pill("Back to edit", filled = false) { backToEdit() }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(10) }
        })
        frame.addView(resultRoot)

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refresh() }
        }
        listOf(widthInput, heightInput, minKbInput, maxKbInput, dpiInput)
            .forEach { it.addTextChangedListener(watcher) }
        return frame
    }

    /** Segmented container: white surface, lite border, clear
     *  selected pill (teal fill + white text) Light + Dark. */
    private fun segmentedRow(topMarginPx: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(AppTheme.bg(Color.WHITE), 12, AppTheme.liteBorder())
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = topMarginPx
            }
        }

    /** Labelled fields row: two fields + a wider third control. */
    private fun fieldRow(
        fields: List<Pair<String, View>>,
        third: Pair<String?, View>,
        topMarginPx: Int
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = topMarginPx
            }
        }
        fields.forEachIndexed { i, (labelText, view) ->
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i > 0) marginStart = dp(10)
                }
            }
            c.addView(label(labelText))
            view.layoutParams = LinearLayout.LayoutParams(-1, dp(46)).apply {
                topMargin = dp(4)
            }
            c.addView(view)
            row.addView(c)
        }
        val c3 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1.25f).apply {
                marginStart = dp(10)
            }
        }
        // Always reserve the same label line (blank for the Resize
        // button) so every control top aligns on one baseline.
        c3.addView(label(third.first ?: ""))
        third.second.layoutParams =
            LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(4) }
        c3.addView(third.second)
        row.addView(c3)
        return row
    }

    // ------------------------------------------------------------------
    // Small view builders
    // ------------------------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun segment(text: String, heightDp: Int = 46, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(heightDp), 1f)
            setOnClickListener { if (!busy) onClick() }
        }

    private fun chip(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(40)).apply {
                marginEnd = dp(10)
            }
            setOnClickListener { if (!busy) onClick() }
        }

    private fun pill(text: String, filled: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            background = if (filled) {
                rounded(AppTheme.bg(getColor(R.color.femilaa_teal)), 14, 0)
            } else {
                rounded(
                    AppTheme.bg(Color.WHITE), 12,
                    AppTheme.border(getColor(R.color.femilaa_teal))
                )
            }
            setTextColor(
                if (filled) Color.WHITE else getColor(R.color.femilaa_teal)
            )
            setOnClickListener { if (!busy) onClick() }
        }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        setTextColor(getColor(R.color.femilaa_text_secondary))
        // Fixed label line: every label shares the same height,
        // left edge and baseline above its textbox.
        includeFontPadding = false
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        layoutParams = LinearLayout.LayoutParams(-1, dp(16))
    }

    private fun numberInput(decimal: Boolean): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or
            if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0
        textSize = 16f
        setTextColor(getColor(R.color.femilaa_text))
        setHintTextColor(getColor(R.color.femilaa_text_secondary))
        background = rounded(AppTheme.bg(Color.WHITE), 12, AppTheme.liteBorder())
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(-1, dp(54)).apply {
            topMargin = dp(6)
        }
        isSingleLine = true
    }

    private fun twoFields(
        label1: String, input1: EditText, label2: String, input2: EditText
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        val col1 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col1.addView(label(label1)); col1.addView(input1)
        val col2 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(14)
            }
        }
        col2.addView(label(label2)); col2.addView(input2)
        row.addView(col1); row.addView(col2)
        return row
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    /** Common starting values; the user edits to their form's
     *  exact requirement. */
    private fun applyPreset(newMode: GovtFormEngine.Mode) {
        mode = newMode
        sizeInMb = false
        when (newMode) {
            GovtFormEngine.Mode.PHOTO -> {
                widthInput.setText("300"); heightInput.setText("450")
                minKbInput.setText("20"); maxKbInput.setText("50")
            }
            GovtFormEngine.Mode.SIGNATURE -> {
                widthInput.setText("300"); heightInput.setText("150")
                minKbInput.setText("10"); maxKbInput.setText("20")
            }
        }
        if (dpiInput.text.isNullOrBlank()) {
            dpiInput.setText(GovtFormEngine.DEFAULT_DPI.toString())
        }
    }

    private fun dpi(): Int =
        dpiInput.text.toString().toIntOrNull()
            ?.coerceIn(50, 1200) ?: GovtFormEngine.DEFAULT_DPI

    private fun widthPx(): Int? =
        widthInput.text.toString().toDoubleOrNull()
            ?.let { GovtFormEngine.toPx(it, unit, dpi()) }

    private fun heightPx(): Int? =
        heightInput.text.toString().toDoubleOrNull()
            ?.let { GovtFormEngine.toPx(it, unit, dpi()) }

    /** Switch px/cm/mm converting the typed values live, so
     *  the exact output px never jumps. */
    private fun switchUnit(newUnit: GovtFormEngine.Unit) {
        if (newUnit == unit) return
        val w = widthPx(); val h = heightPx()
        unit = newUnit
        fun fmt(px: Int?): String {
            if (px == null) return ""
            return when (newUnit) {
                GovtFormEngine.Unit.PX -> px.toString()
                GovtFormEngine.Unit.CM -> trimNum(px * 2.54 / dpi(), 2)
                GovtFormEngine.Unit.MM -> trimNum(px * 25.4 / dpi(), 1)
            }
        }
        widthInput.setText(fmt(w)); heightInput.setText(fmt(h))
        refresh()
    }

    /** Switch KB/MB converting min/max live (1 MB = 1024 KB).
     *  v0.1.364 (Low): directional rounding — the MAX only
     *  ever rounds DOWN and the MIN only ever rounds UP, so
     *  a unit switch can never push the cap above (or the
     *  floor below) the portal limit the user typed. */
    private fun switchSizeUnit(toMb: Boolean) {
        if (toMb == sizeInMb) return
        fun conv(input: EditText, isMax: Boolean): String {
            val v = input.text.toString().toDoubleOrNull() ?: return ""
            return if (toMb) {
                val mb = v / 1024.0
                val scaled = mb * 1000.0
                val rounded = if (isMax) {
                    Math.floor(scaled + 1e-9) / 1000.0
                } else {
                    Math.ceil(scaled - 1e-9) / 1000.0
                }
                trimNum(rounded, 3)
            } else {
                val kb = v * 1024.0
                val rounded = if (isMax) {
                    Math.floor(kb + 1e-9)
                } else {
                    Math.ceil(kb - 1e-9)
                }
                trimNum(rounded, 0)
            }
        }
        val min = conv(minKbInput, isMax = false)
        val max = conv(maxKbInput, isMax = true)
        sizeInMb = toMb
        minKbInput.setText(min); maxKbInput.setText(max)
        refresh()
    }

    private fun trimNum(v: Double, decimals: Int): String =
        String.format("%.${decimals}f", v).trimEnd('0').trimEnd('.')

    /** v0.1.364 (Low): decimal KB limits round TOWARD the
     *  portal-safe side. Max 50.5 KB floors to a 50 KB cap
     *  (Math.round made it 51 KB — a file the portal would
     *  reject for exceeding 50.5). Min ceils for the same
     *  reason in reverse. The tiny epsilon only absorbs
     *  binary floating-point dust on exact values. */
    private fun minKb(): Int? = minKbInput.text.toString().toDoubleOrNull()
        ?.let {
            Math.ceil((if (sizeInMb) it * 1024 else it) - 1e-9).toInt()
        }

    private fun maxKb(): Int? = maxKbInput.text.toString().toDoubleOrNull()
        ?.let {
            Math.floor((if (sizeInMb) it * 1024 else it) + 1e-9).toInt()
        }

    private fun refresh() {
        styleSegment(photoTab, mode == GovtFormEngine.Mode.PHOTO)
        styleSegment(signTab, mode == GovtFormEngine.Mode.SIGNATURE)
        if (::signStyleRow.isInitialized) {
            signStyleRow.visibility =
                if (mode == GovtFormEngine.Mode.SIGNATURE) View.VISIBLE else View.GONE
            styleSegment(originalTab, !cleanWhite)
            styleSegment(cleanTab, cleanWhite)
        }
        styleSegment(unitPx, unit == GovtFormEngine.Unit.PX)
        styleSegment(unitCm, unit == GovtFormEngine.Unit.CM)
        styleSegment(unitMm, unit == GovtFormEngine.Unit.MM)
        styleSegment(kbBtn, !sizeInMb)
        styleSegment(mbBtn, sizeInMb)
        styleSegment(jpgBtn, format == GovtFormEngine.OutFormat.JPG)
        styleSegment(pngBtn, format == GovtFormEngine.OutFormat.PNG)

        val w = widthPx()
        val h = heightPx()
        val minKb = minKb()
        val maxKb = maxKb()
        val kbPart = when {
            minKb != null && maxKb != null -> "$minKb–$maxKb KB"
            maxKb != null -> "up to $maxKb KB"
            minKb != null -> "at least $minKb KB"
            else -> "any size"
        }
        exactOutputLine.text = if (w != null && h != null) {
            "Exact output: $w × $h px • $kbPart • ${format.name}"
        } else {
            "Exact output: enter width and height"
        }
        if (w != null && h != null && w > 0 && h > 0) {
            cropView.targetAspect = w.toFloat() / h
        }
    }

    private fun styleSegment(view: TextView, selected: Boolean) {
        view.background = if (selected) {
            rounded(AppTheme.bg(getColor(R.color.femilaa_teal)), 11, 0)
        } else {
            ColorDrawable(Color.TRANSPARENT)
        }
        view.setTextColor(
            if (selected) Color.WHITE
            else getColor(R.color.femilaa_text_secondary)
        )
    }

    private fun styleChip(view: TextView, selected: Boolean) {
        view.background = if (selected) {
            rounded(AppTheme.bg(getColor(R.color.femilaa_teal)), 20, 0)
        } else {
            rounded(AppTheme.bg(Color.WHITE), 20, AppTheme.liteBorder())
        }
        view.setTextColor(
            if (selected) Color.WHITE
            else getColor(R.color.femilaa_text_secondary)
        )
    }

    // ------------------------------------------------------------------
    // Pick / resize / save
    // ------------------------------------------------------------------

    /**
     * v0.1.350: file copy, name/size queries, bounds and the
     * preview decode run on an IO thread — a large photo used
     * to freeze the UI here. Design/result unchanged: the same
     * preview bitmap (1024 cap) and dims commit on the UI
     * thread when ready. A delayed loading dialog (300 ms)
     * avoids a flash for small images. Only a successful,
     * still-current load commits; the previous image stays
     * intact on failure, and a stale load (rapid pick / Back /
     * destroy) recycles its bitmap and deletes its copy.
     */
    private fun onPicked(uri: Uri) {
        val generation = ++pickGeneration
        loadingPick = true
        schedulePickProgress(generation)
        thread {
            var copy: File? = null
            var preview: Bitmap? = null
            try {
                val name = FileUtils.fileName(contentResolver, uri)
                val size = FileUtils.fileSize(contentResolver, uri)
                copy = FileUtils.copyUriToCache(
                    this, uri, "femilaa_govt_input_${System.currentTimeMillis()}"
                )
                if (copy == null) throw IllegalStateException("copy")
                val bounds = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(copy.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    throw IllegalStateException("bounds")
                }
                val dims = FileUtils.exifCorrectedDims(
                    copy.absolutePath, bounds.outWidth, bounds.outHeight
                )
                preview = FileUtils.decodeBitmapWithExif(copy.absolutePath, 1024)
                val loadedCopy = copy
                val loadedPreview = preview
                runOnUiThread {
                    if (generation != pickGeneration || isDestroyed || isFinishing) {
                        // Stale load: never commit over a newer
                        // pick or a dead screen.
                        try { loadedPreview?.recycle() } catch (_: Throwable) { }
                        try { loadedCopy.delete() } catch (_: Throwable) { }
                        return@runOnUiThread
                    }
                    loadingPick = false
                    hidePickProgress()
                    val oldInput = inputFile
                    val oldPreview = previewBmp
                    inputName = name
                    inputSize = size
                    inputFile = loadedCopy
                    inputW = dims.first
                    inputH = dims.second
                    previewBmp = loadedPreview
                    cropView.bitmap = loadedPreview
                    // A new pick makes any old result stale.
                    clearResult()
                    refresh()
                    if (oldPreview != null && oldPreview !== loadedPreview) {
                        try { oldPreview.recycle() } catch (_: Throwable) { }
                    }
                    // Delete the replaced copy only when no
                    // resize is reading it.
                    if (!busy && oldInput != null && oldInput !== loadedCopy) {
                        try { oldInput.delete() } catch (_: Throwable) { }
                    }
                }
            } catch (_: Throwable) {
                try { preview?.recycle() } catch (_: Throwable) { }
                try { copy?.delete() } catch (_: Throwable) { }
                runOnUiThread {
                    if (generation != pickGeneration || isDestroyed || isFinishing) {
                        return@runOnUiThread
                    }
                    loadingPick = false
                    hidePickProgress()
                    Toast.makeText(
                        this, "Could not open that image", Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun schedulePickProgress(generation: Int) {
        hidePickProgress()
        val runnable = Runnable {
            if (generation == pickGeneration && loadingPick &&
                !isDestroyed && !isFinishing
            ) {
                pickProgressDialog = showProgress("Loading image…")
            }
        }
        pickProgressRunnable = runnable
        pickProgressHandler.postDelayed(runnable, 300)
    }

    private fun hidePickProgress() {
        pickProgressRunnable?.let { pickProgressHandler.removeCallbacks(it) }
        pickProgressRunnable = null
        try { pickProgressDialog?.dismiss() } catch (_: Throwable) { }
        pickProgressDialog = null
    }

    private fun clearResult() {
        // v0.1.358 (M10): drop in-use protection.
        resultFile?.let {
            try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { }
        }
        resultFile = null
        resultSaved = false
        // v0.1.356 (H5): free the old result preview.
        if (::resultThumb.isInitialized) resultThumb.setImageBitmap(null)
        try { resultThumbBmp?.recycle() } catch (_: Throwable) { }
        resultThumbBmp = null
        if (::resultRoot.isInitialized) resultRoot.visibility = View.GONE
        if (::editRoot.isInitialized) editRoot.visibility = View.VISIBLE
    }

    private fun backToEdit() {
        if (busy) return
        resultRoot.visibility = View.GONE
        editRoot.visibility = View.VISIBLE
    }

    private fun startResize(fromResult: Boolean = false) {
        // v0.1.356: double-tap guard (busy was set but never
        // checked, so two runs raced one progress dialog).
        if (busy) return
        if (loadingPick) {
            Toast.makeText(this, "Loading image…", Toast.LENGTH_SHORT).show()
            return
        }
        val input = inputFile
        if (input == null) {
            Toast.makeText(
                this,
                if (mode == GovtFormEngine.Mode.PHOTO) {
                    "Pick your photo first"
                } else {
                    "Pick your signature first"
                },
                Toast.LENGTH_SHORT
            ).show()
            pickImage.launch("image/*")
            return
        }
        val w = widthPx()
        val h = heightPx()
        if (w == null || h == null ||
            !GovtFormEngine.isValidPx(w) || !GovtFormEngine.isValidPx(h)
        ) {
            Toast.makeText(
                this,
                "Width / height must be ${GovtFormEngine.MIN_PX}–" +
                    "${GovtFormEngine.MAX_PX} px",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val minKb = minKb()
        val maxKb = maxKb()
        if ((minKb != null && minKb < 1) || (maxKb != null && maxKb < 1) ||
            (minKb != null && maxKb != null && minKb > maxKb)
        ) {
            Toast.makeText(
                this, "Check min / max KB — min cannot be above max",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!fromResult) cleanWhite = false // Original default
        val c = cropView.crop
        val req = GovtFormEngine.Requirement(
            mode, w, h, minKb, maxKb, format,
            c.left, c.top, c.right, c.bottom, hasCrop = true,
            cleanWhite = cleanWhite, dpi = dpi()
        )
        busy = true
        val progress = showProgress()
        thread {
            var error: String? = null
            var outFile: File? = null
            var result: GovtFormEngine.Result? = null
            var source: Bitmap? = null
            var thumb: Bitmap? = null
            try {
                // v0.1.356 (H9): decode only as large as the
                // exact output needs (typical form photo is
                // ~200px; decoding 4000px + engine copies
                // OOMed low-RAM phones). 6x headroom keeps
                // crop quality; capped at the old 4000.
                val decodeCap = (maxOf(w, h) * 6).coerceIn(1600, 4000)
                source = FileUtils.decodeBitmapWithExif(
                    input.absolutePath, decodeCap
                ) ?: throw IllegalStateException("decode")
                result = GovtFormEngine.process(source, req)
                outFile = File(
                    cacheDir,
                    "femilaa_govt_${System.currentTimeMillis()}." +
                        req.format.extension
                )
                outFile.writeBytes(result.bytes)
                // v0.1.356 (H5): decode the result preview
                // HERE, capped at 1024px. showResult used to
                // full-decode the exact-size file (up to
                // 4000x4000 = ~64 MB) on the UI thread —
                // freeze / OOM on the result screen. A thumb
                // failure never fails the resize itself.
                thumb = try {
                    FileUtils.decodeBitmapWithExif(
                        outFile.absolutePath, 1024
                    )
                } catch (_: Throwable) {
                    null
                }
            } catch (e: Throwable) {
                // v0.1.356 (H9): OutOfMemoryError is an Error,
                // not an Exception — it killed this thread
                // and left the progress dialog stuck forever
                // with busy=true. Catch everything, always
                // dismiss + report below.
                error = "Could not resize that image"
            } finally {
                try { source?.recycle() } catch (_: Throwable) { }
            }
            runOnUiThread {
                busy = false
                progress.dismiss()
                if (isDestroyed || isFinishing) {
                    try { thumb?.recycle() } catch (_: Throwable) { }
                    return@runOnUiThread
                }
                if (error != null || outFile == null || result == null) {
                    try { thumb?.recycle() } catch (_: Throwable) { }
                    Toast.makeText(this, error ?: "Failed", Toast.LENGTH_SHORT)
                        .show()
                    return@runOnUiThread
                }
                showResult(outFile, result, thumb)
            }
        }
    }

    private fun showResult(
        file: File, result: GovtFormEngine.Result, thumb: Bitmap?
    ) {
        // v0.1.358 (M10): unsaved Govt result must not be
        // cache-cleared before Save.
        resultFile?.let {
            if (it != file) {
                try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { }
            }
        }
        resultFile = file
        try { CacheManager.markInUse(file) } catch (_: Throwable) { }
        resultSaved = false
        // v0.1.356 (H5): thumb arrives decoded (capped, off
        // the UI thread); swap it in and free the previous
        // result preview instead of leaking it each run.
        val oldThumb = resultThumbBmp
        resultThumbBmp = thumb
        resultThumb.setImageBitmap(thumb)
        if (oldThumb != null && oldThumb !== thumb) {
            try { oldThumb.recycle() } catch (_: Throwable) { }
        }
        resultInfo.text =
            "${result.widthPx} × ${result.heightPx} px • " +
                "${String.format("%.1f", result.sizeKb)} KB • " +
                result.format.name
        resultNote.text = result.note
            ?: "Exact size ready — Save to keep it in Pictures/Femilaa"
        saveBtn.text = "Save"
        saveBtn.isEnabled = true
        saveBtn.alpha = 1f
        // Result is its own next screen; Back returns to edit.
        editRoot.visibility = View.GONE
        resultRoot.visibility = View.VISIBLE
    }

    private fun saveResult() {
        val file = resultFile ?: return
        if (resultSaved || busy) return
        busy = true
        thread {
          try {
            val kind = if (mode == GovtFormEngine.Mode.PHOTO) "Photo" else "Signature"
            val dims = "${widthPx() ?: 0}x${heightPx() ?: 0}"
            val displayName = "Govt_${kind}_$dims.${file.extension}"
            val savedUri = MediaStoreSaver.save(
                this, file, MediaStoreSaver.Kind.IMAGE, displayName,
                format.mime
            )
            runOnUiThread {
                busy = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (savedUri == null) {
                    Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                resultSaved = true
                saveBtn.text = "Saved ✓"
                saveBtn.isEnabled = false
                saveBtn.alpha = 0.6f
                SavedDialog.show(
                    this, file, savedUri,
                    if (format == GovtFormEngine.OutFormat.JPG) {
                        ImageCompressor.Format.JPEG
                    } else {
                        ImageCompressor.Format.PNG
                    },
                    thumbFile = file,
                    onDismiss = { finish() }
                )
            }
          } catch (_: Throwable) {
            runOnUiThread {
                busy = false
                if (!isDestroyed && !isFinishing) {
                    Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show()
                }
            }
          }
        }
    }

    private fun showProgress(
        message: String = "Resizing to exact size…"
    ): android.app.Dialog {
        val dialog = AppTheme.dialog(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        row.addView(ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(
                getColor(R.color.femilaa_teal)
            )
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        })
        row.addView(TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dp(14)
            }
        })
        val outer = FrameLayout(this).apply {
            setPadding(dp(32), 0, dp(32), 0)
            addView(row)
        }
        dialog.setContentView(outer)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.setCancelable(false)
        dialog.show()
        return dialog
    }

    /** Back: unsaved result asks first (existing pattern);
     *  otherwise leave straight away. */
    private fun backStep() {
        if (loadingPick) {
            // Leaving mid-load: invalidate the load (its copy /
            // bitmap are cleaned up when it lands) and leave.
            pickGeneration++
            loadingPick = false
            hidePickProgress()
            finish()
            return
        }
        if (busy) return
        if (::resultRoot.isInitialized &&
            resultRoot.visibility == View.VISIBLE
        ) {
            backToEdit()
            return
        }
        if (resultFile != null && !resultSaved) {
            val dialog = AppTheme.dialog(this)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(
                    AppTheme.bg(Color.WHITE), 20, AppTheme.liteBorder()
                )
                setPadding(dp(24), dp(24), dp(24), dp(24))
            }
            card.addView(TextView(this).apply {
                text = "Leave without saving?"
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            })
            card.addView(TextView(this).apply {
                text = "Your resized image is not saved yet."
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(8)
                }
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(20)
                }
            }
            row.addView(pill("Stay", filled = false) { dialog.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply {
                    marginEnd = dp(8)
                }
            })
            row.addView(pill("Leave", filled = true) {
                dialog.dismiss(); finish()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply {
                    marginStart = dp(8)
                }
            })
            card.addView(row)
            val outer = FrameLayout(this).apply {
                setPadding(dp(24), 0, dp(24), 0)
                addView(card)
            }
            dialog.setContentView(outer)
            dialog.window?.setBackgroundDrawable(
                ColorDrawable(Color.TRANSPARENT)
            )
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            dialog.show()
        } else {
            finish()
        }
    }

    override fun onDestroy() {
        resultFile?.let {
            try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { }
        }
        pickGeneration++
        loadingPick = false
        hidePickProgress()
        try { previewBmp?.recycle() } catch (_: Throwable) { }
        previewBmp = null
        try { resultThumbBmp?.recycle() } catch (_: Throwable) { }
        resultThumbBmp = null
        super.onDestroy()
    }
}
