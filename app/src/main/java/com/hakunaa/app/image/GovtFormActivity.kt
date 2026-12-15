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
import com.hakunaa.app.R
import com.hakunaa.app.core.AppTheme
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

    // Views kept for state refresh.
    private lateinit var photoTab: TextView
    private lateinit var signTab: TextView
    private lateinit var pickCard: LinearLayout
    private lateinit var thumb: ImageView
    private lateinit var pickTitle: TextView
    private lateinit var pickSub: TextView
    private lateinit var pickBtn: TextView
    private lateinit var widthInput: EditText
    private lateinit var heightInput: EditText
    private lateinit var minKbInput: EditText
    private lateinit var maxKbInput: EditText
    private lateinit var dpiInput: EditText
    private lateinit var unitPx: TextView
    private lateinit var unitCm: TextView
    private lateinit var unitMm: TextView
    private lateinit var pxSummary: TextView
    private lateinit var jpgBtn: TextView
    private lateinit var pngBtn: TextView
    private lateinit var exactSummary: TextView
    private lateinit var exactOutputLine: TextView
    private lateinit var resizeBtn: TextView
    private lateinit var resultCard: LinearLayout
    private lateinit var resultThumb: ImageView
    private lateinit var resultInfo: TextView
    private lateinit var resultNote: TextView
    private lateinit var saveBtn: TextView
    private lateinit var cropView: GovtCropView
    private lateinit var livePreview: ImageView
    private lateinit var liveInfo: TextView
    private var previewBmp: Bitmap? = null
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
        // crop/preview. No second Pick inside the tool.
        if (savedInstanceState == null) {
            intent.getStringExtra(EXTRA_IMAGE_URI)?.let { onPicked(Uri.parse(it)) }
        }
    }

    // ------------------------------------------------------------------
    // Screen (code-built, Light + Dark at source, teal identity)
    // ------------------------------------------------------------------

    private fun buildScreen(): View {
        // ONE screen, no scroll: crop/preview flex by weight,
        // inputs/buttons always visible. Keyboard (adjustResize)
        // shrinks the flexible crop/preview, never the controls.
        val page = AppTheme.page(Color.parseColor("#F4F8F7"))
        val frame = FrameLayout(this).apply { setBackgroundColor(page) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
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
            setTextColor(getColor(R.color.hakunaa_text))
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { backStep() }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(44))
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titles.addView(TextView(this).apply {
            text = "Govt Form Resize"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        titles.addView(TextView(this).apply {
            text = "Exact size for government forms"
            textSize = 12f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
        })
        header.addView(titles)
        col.addView(header)

        // Photo / Signature segmented.
        val toggle = segmentedRow(dp(8))
        photoTab = segment("Photo", 42) { applyPreset(GovtFormEngine.Mode.PHOTO); refresh() }
        signTab = segment("Signature", 42) {
            applyPreset(GovtFormEngine.Mode.SIGNATURE); refresh()
        }
        toggle.addView(photoTab); toggle.addView(signTab)
        col.addView(toggle)

        // Signature style: Original default / Clean White.
        signStyleRow = segmentedRow(dp(6)).apply { visibility = View.GONE }
        originalTab = segment("Original", 36) { cleanWhite = false; refresh() }
        cleanTab = segment("Clean White", 36) { cleanWhite = true; refresh() }
        signStyleRow.addView(originalTab); signStyleRow.addView(cleanTab)
        col.addView(signStyleRow)

        // Compact image row (no Pick card — intro already picked).
        pickCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(AppTheme.bg(Color.parseColor("#DFF3F1")), 10, 0)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        pickCard.addView(thumb)
        val pickTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) }
        }
        pickTitle = TextView(this).apply {
            textSize = 14f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text)); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        pickSub = TextView(this).apply {
            textSize = 11f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
        }
        pickTexts.addView(pickTitle); pickTexts.addView(pickSub)
        pickCard.addView(pickTexts)
        pickBtn = pill("Change image", filled = false) {
            if (!busy) pickImage.launch("image/*")
        }.apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(dp(116), dp(36))
        }
        pickCard.addView(pickBtn)
        col.addView(pickCard)

        // Crop label + live info.
        val cropHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
        cropHead.addView(TextView(this).apply {
            text = "Adjust crop"
            textSize = 15f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        liveInfo = TextView(this).apply {
            textSize = 11f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        cropHead.addView(liveInfo)
        col.addView(cropHead)

        cropView = GovtCropView(this).apply {
            background = rounded(AppTheme.bg(Color.parseColor("#EFF8F4")), 14, AppTheme.liteBorder())
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1.25f).apply { topMargin = dp(6) }
            onCropChanged = { updateLivePreview() }
        }
        col.addView(cropView)

        // Live preview + exact summary, flexible height.
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 0.85f).apply { topMargin = dp(8) }
        }
        livePreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(AppTheme.bg(Color.WHITE), 14, AppTheme.liteBorder())
            layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
        }
        previewRow.addView(livePreview)
        val summaryCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(AppTheme.bg(Color.parseColor("#DFF3F1")), 14, 0)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(126), -1).apply { marginStart = dp(10) }
        }
        summaryCol.addView(TextView(this).apply {
            text = "✓ Exact output"
            textSize = 13f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        exactSummary = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
        }
        summaryCol.addView(exactSummary)
        pxSummary = TextView(this).apply {
            textSize = 12f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_teal))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
        }
        summaryCol.addView(pxSummary)
        previewRow.addView(summaryCol)
        col.addView(previewRow)

        // Requirement row 1: Width | Height | px/cm/mm segmented.
        widthInput = numberInput(decimal = true)
        heightInput = numberInput(decimal = true)
        val unitSeg = segmentedRow(0)
        unitPx = segment("px", 44) { switchUnit(GovtFormEngine.Unit.PX) }
        unitCm = segment("cm", 44) { switchUnit(GovtFormEngine.Unit.CM) }
        unitMm = segment("mm", 44) { switchUnit(GovtFormEngine.Unit.MM) }
        unitSeg.addView(unitPx); unitSeg.addView(unitCm); unitSeg.addView(unitMm)
        col.addView(fieldRow(
            listOf("Width" to widthInput, "Height" to heightInput),
            "Unit" to unitSeg, dp(10)
        ))

        // Requirement row 2: Min | Max | KB/MB segmented.
        minKbInput = numberInput(decimal = true)
        maxKbInput = numberInput(decimal = true)
        val sizeSeg = segmentedRow(0)
        kbBtn = segment("KB", 44) { switchSizeUnit(false) }
        mbBtn = segment("MB", 44) { switchSizeUnit(true) }
        sizeSeg.addView(kbBtn); sizeSeg.addView(mbBtn)
        col.addView(fieldRow(
            listOf("Min size" to minKbInput, "Max size" to maxKbInput),
            "Size unit" to sizeSeg, dp(8)
        ))

        // Exact output summary line above Resize (live). Fixed
        // height; crop/preview flex absorbs it — still no scroll.
        exactOutputLine = TextView(this).apply {
            textSize = 13f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_teal))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            background = rounded(AppTheme.bg(Color.parseColor("#DFF3F1")), 12, 0)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8)
            }
        }
        col.addView(exactOutputLine)

        // Row 3: Format segmented | DPI | Resize.
        val fmtSeg = segmentedRow(0)
        jpgBtn = segment("JPG", 44) { format = GovtFormEngine.OutFormat.JPG; refresh() }
        pngBtn = segment("PNG", 44) { format = GovtFormEngine.OutFormat.PNG; refresh() }
        fmtSeg.addView(jpgBtn); fmtSeg.addView(pngBtn)
        dpiInput = numberInput(decimal = false)
        resizeBtn = pill("Resize", filled = true) { startResize() }.apply {
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(16) }
        }
        col.addView(fieldRow(
            listOf("Format" to fmtSeg, "DPI" to dpiInput),
            null to resizeBtn, dp(8)
        ))

        // ---- Result next screen (hidden until Resize) ----
        resultRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
        }
        val rHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rHeader.addView(TextView(this).apply {
            text = "‹"; textSize = 30f
            setTextColor(getColor(R.color.hakunaa_text))
            gravity = Gravity.CENTER; isClickable = true
            setOnClickListener { backToEdit() }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(44))
        })
        val rTitles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        rTitles.addView(TextView(this).apply {
            text = "Result"; textSize = 20f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        rTitles.addView(TextView(this).apply {
            text = "Exact size ready — Save to keep it"
            textSize = 12f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
        })
        rHeader.addView(rTitles)
        resultRoot.addView(rHeader)

        resultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) }
        }
        resultThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(AppTheme.bg(Color.parseColor("#EFF8F4")), 12, 0)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        resultCard.addView(resultThumb)
        resultInfo = TextView(this).apply {
            textSize = 16f; setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        resultCard.addView(resultInfo)
        resultNote = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
        }
        resultCard.addView(resultNote)
        resultRoot.addView(resultCard)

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
        if (third.first != null) {
            c3.addView(label(third.first!!))
            third.second.layoutParams =
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
        }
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
                rounded(AppTheme.bg(getColor(R.color.hakunaa_teal)), 14, 0)
            } else {
                rounded(
                    AppTheme.bg(Color.WHITE), 12,
                    AppTheme.border(getColor(R.color.hakunaa_teal))
                )
            }
            setTextColor(
                if (filled) Color.WHITE else getColor(R.color.hakunaa_teal)
            )
            setOnClickListener { if (!busy) onClick() }
        }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        setTextColor(getColor(R.color.hakunaa_text_secondary))
    }

    private fun numberInput(decimal: Boolean): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or
            if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0
        textSize = 16f
        setTextColor(getColor(R.color.hakunaa_text))
        setHintTextColor(getColor(R.color.hakunaa_text_secondary))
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
                topMargin = dp(14)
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

    /** Switch KB/MB converting min/max live (1 MB = 1024 KB). */
    private fun switchSizeUnit(toMb: Boolean) {
        if (toMb == sizeInMb) return
        fun conv(input: EditText): String {
            val v = input.text.toString().toDoubleOrNull() ?: return ""
            return if (toMb) trimNum(v / 1024.0, 3) else trimNum(v * 1024.0, 0)
        }
        val min = conv(minKbInput); val max = conv(maxKbInput)
        sizeInMb = toMb
        minKbInput.setText(min); maxKbInput.setText(max)
        refresh()
    }

    private fun trimNum(v: Double, decimals: Int): String =
        String.format("%.${decimals}f", v).trimEnd('0').trimEnd('.')

    private fun minKb(): Int? = minKbInput.text.toString().toDoubleOrNull()
        ?.let { Math.round(if (sizeInMb) it * 1024 else it).toInt() }

    private fun maxKb(): Int? = maxKbInput.text.toString().toDoubleOrNull()
        ?.let { Math.round(if (sizeInMb) it * 1024 else it).toInt() }

    private fun refresh() {
        styleSegment(photoTab, mode == GovtFormEngine.Mode.PHOTO)
        styleSegment(signTab, mode == GovtFormEngine.Mode.SIGNATURE)
        signStyleRow.visibility =
            if (mode == GovtFormEngine.Mode.SIGNATURE) View.VISIBLE else View.GONE
        styleSegment(originalTab, !cleanWhite)
        styleSegment(cleanTab, cleanWhite)
        styleSegment(unitPx, unit == GovtFormEngine.Unit.PX)
        styleSegment(unitCm, unit == GovtFormEngine.Unit.CM)
        styleSegment(unitMm, unit == GovtFormEngine.Unit.MM)
        styleSegment(kbBtn, !sizeInMb)
        styleSegment(mbBtn, sizeInMb)
        styleSegment(jpgBtn, format == GovtFormEngine.OutFormat.JPG)
        styleSegment(pngBtn, format == GovtFormEngine.OutFormat.PNG)

        if (inputFile == null) {
            pickTitle.text = if (mode == GovtFormEngine.Mode.PHOTO) {
                "Photo"
            } else {
                "Signature"
            }
            pickSub.text = "No image loaded"
        } else {
            pickTitle.text = inputName
            pickSub.text = "$inputW × $inputH px • ${FileUtils.formatSize(inputSize)}"
        }
        pickBtn.text = "Change image"

        val w = widthPx()
        val h = heightPx()
        pxSummary.text = if (w != null && h != null) "= $w × $h px" else ""
        val minKb = minKb()
        val maxKb = maxKb()
        val kbPart = when {
            minKb != null && maxKb != null -> "$minKb–$maxKb KB"
            maxKb != null -> "up to $maxKb KB"
            minKb != null -> "at least $minKb KB"
            else -> "any size"
        }
        exactSummary.text = if (w != null && h != null) {
            "$w × $h px • ${format.name} • $kbPart • ${dpi()} DPI"
        } else {
            "Enter width and height"
        }
        exactOutputLine.text = if (w != null && h != null) {
            "Exact output: $w × $h px • $kbPart • ${format.name}"
        } else {
            "Exact output: enter width and height"
        }
        if (w != null && h != null && w > 0 && h > 0) {
            cropView.targetAspect = w.toFloat() / h
        }
        updateLivePreview()
    }

    /** Excellent live preview: the exact cropped region at the
     *  exact output ratio, updated on every crop / requirement
     *  change. Signature previews on white, like the output. */
    private fun updateLivePreview() {
        val bmp = previewBmp ?: run {
            liveInfo.text = "Preview appears after you pick an image"
            return
        }
        val w = widthPx(); val h = heightPx()
        val c = cropView.crop
        val left = (c.left * bmp.width).toInt().coerceIn(0, bmp.width - 1)
        val top = (c.top * bmp.height).toInt().coerceIn(0, bmp.height - 1)
        val cw = ((c.right - c.left) * bmp.width).toInt()
            .coerceIn(1, bmp.width - left)
        val ch = ((c.bottom - c.top) * bmp.height).toInt()
            .coerceIn(1, bmp.height - top)
        val region = Bitmap.createBitmap(bmp, left, top, cw, ch)
        val shown = if (mode == GovtFormEngine.Mode.SIGNATURE && cleanWhite) {
            val canvasBmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(canvasBmp)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(region, 0f, 0f, null)
            region.recycle()
            canvasBmp
        } else region
        livePreview.setImageBitmap(shown)
        liveInfo.text = if (w != null && h != null) {
            "Preview • exact output $w × $h px • ${format.name}"
        } else {
            "Preview"
        }
    }

    private fun styleSegment(view: TextView, selected: Boolean) {
        view.background = if (selected) {
            rounded(AppTheme.bg(getColor(R.color.hakunaa_teal)), 11, 0)
        } else {
            ColorDrawable(Color.TRANSPARENT)
        }
        view.setTextColor(
            if (selected) Color.WHITE
            else getColor(R.color.hakunaa_text_secondary)
        )
    }

    private fun styleChip(view: TextView, selected: Boolean) {
        view.background = if (selected) {
            rounded(AppTheme.bg(getColor(R.color.hakunaa_teal)), 20, 0)
        } else {
            rounded(AppTheme.bg(Color.WHITE), 20, AppTheme.liteBorder())
        }
        view.setTextColor(
            if (selected) Color.WHITE
            else getColor(R.color.hakunaa_text_secondary)
        )
    }

    // ------------------------------------------------------------------
    // Pick / resize / save
    // ------------------------------------------------------------------

    private fun onPicked(uri: Uri) {
        inputName = FileUtils.fileName(contentResolver, uri)
        inputSize = FileUtils.fileSize(contentResolver, uri)
        val copy = FileUtils.copyUriToCache(
            this, uri, "hakunaa_govt_input_${System.currentTimeMillis()}"
        )
        if (copy == null) {
            Toast.makeText(this, "Could not open that image", Toast.LENGTH_SHORT)
                .show()
            return
        }
        inputFile = copy
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(copy.absolutePath, bounds)
        val dims = FileUtils.exifCorrectedDims(
            copy.absolutePath, bounds.outWidth, bounds.outHeight
        )
        inputW = dims.first
        inputH = dims.second
        val thumbBmp = FileUtils.decodeBitmapWithExif(copy.absolutePath, 256)
        if (thumbBmp != null) thumb.setImageBitmap(thumbBmp)
        previewBmp = FileUtils.decodeBitmapWithExif(copy.absolutePath, 1024)
        cropView.bitmap = previewBmp
        // A new pick makes any old result stale.
        clearResult()
        refresh()
    }

    private fun clearResult() {
        resultFile = null
        resultSaved = false
        if (::resultRoot.isInitialized) resultRoot.visibility = View.GONE
        if (::editRoot.isInitialized) editRoot.visibility = View.VISIBLE
    }

    private fun backToEdit() {
        if (busy) return
        resultRoot.visibility = View.GONE
        editRoot.visibility = View.VISIBLE
    }

    private fun startResize() {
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
        val c = cropView.crop
        val req = GovtFormEngine.Requirement(
            mode, w, h, minKb, maxKb, format,
            c.left, c.top, c.right, c.bottom, hasCrop = true,
            cleanWhite = cleanWhite
        )
        busy = true
        val progress = showProgress()
        thread {
            var error: String? = null
            var outFile: File? = null
            var result: GovtFormEngine.Result? = null
            try {
                val source: Bitmap = FileUtils.decodeBitmapWithExif(
                    input.absolutePath, 4000
                ) ?: throw IllegalStateException("decode")
                result = GovtFormEngine.process(source, req)
                source.recycle()
                outFile = File(
                    cacheDir,
                    "hakunaa_govt_${System.currentTimeMillis()}." +
                        req.format.extension
                )
                outFile.writeBytes(result.bytes)
            } catch (e: Exception) {
                error = "Could not resize that image"
            }
            runOnUiThread {
                busy = false
                progress.dismiss()
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (error != null || outFile == null || result == null) {
                    Toast.makeText(this, error ?: "Failed", Toast.LENGTH_SHORT)
                        .show()
                    return@runOnUiThread
                }
                showResult(outFile, result)
            }
        }
    }

    private fun showResult(file: File, result: GovtFormEngine.Result) {
        resultFile = file
        resultSaved = false
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        if (bmp != null) resultThumb.setImageBitmap(bmp)
        resultInfo.text =
            "${result.widthPx} × ${result.heightPx} px • " +
                "${String.format("%.1f", result.sizeKb)} KB • " +
                result.format.name
        resultNote.text = result.note
            ?: "Exact size ready — Save to keep it in Pictures/Hakunaa"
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
        }
    }

    private fun showProgress(): android.app.Dialog {
        val dialog = AppTheme.dialog(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        row.addView(ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(
                getColor(R.color.hakunaa_teal)
            )
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        })
        row.addView(TextView(this).apply {
            text = "Resizing to exact size…"
            textSize = 15f
            setTextColor(getColor(R.color.hakunaa_text))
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
                setTextColor(getColor(R.color.hakunaa_text))
            })
            card.addView(TextView(this).apply {
                text = "Your resized image is not saved yet."
                textSize = 14f
                setTextColor(getColor(R.color.hakunaa_text_secondary))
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
}
