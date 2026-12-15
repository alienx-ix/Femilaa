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
import android.widget.ScrollView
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
    }

    // ------------------------------------------------------------------
    // Screen (code-built, Light + Dark at source, teal identity)
    // ------------------------------------------------------------------

    private fun buildScreen(): View {
        val page = AppTheme.page(Color.parseColor("#F4F8F7"))
        val scroll = ScrollView(this).apply {
            setBackgroundColor(page)
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
        }
        scroll.addView(col)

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
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(48))
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titles.addView(TextView(this).apply {
            text = "Govt Form Resize"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        titles.addView(TextView(this).apply {
            text = "Exact size for government forms"
            textSize = 13f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
        })
        header.addView(titles)
        col.addView(header)

        // Photo / Signature toggle.
        val toggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(AppTheme.bg(Color.WHITE), 14, AppTheme.liteBorder())
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(16)
            }
        }
        photoTab = segment("Photo") { applyPreset(GovtFormEngine.Mode.PHOTO); refresh() }
        signTab = segment("Signature") {
            applyPreset(GovtFormEngine.Mode.SIGNATURE); refresh()
        }
        toggle.addView(photoTab)
        toggle.addView(signTab)
        col.addView(toggle)

        // Signature style toggle (Signature mode only):
        // Original natural is the default; Clean White optional.
        signStyleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(AppTheme.bg(Color.WHITE), 14, AppTheme.liteBorder())
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
            }
            visibility = View.GONE
        }
        originalTab = segment("Original") { cleanWhite = false; refresh() }
        cleanTab = segment("Clean White") { cleanWhite = true; refresh() }
        signStyleRow.addView(originalTab)
        signStyleRow.addView(cleanTab)
        col.addView(signStyleRow)

        // Pick card.
        pickCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(14)
            }
            isClickable = true
            setOnClickListener { if (!busy) pickImage.launch("image/*") }
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(AppTheme.bg(Color.parseColor("#DFF3F1")), 12, 0)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        pickCard.addView(thumb)
        val pickTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(14)
            }
        }
        pickTitle = TextView(this).apply {
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        pickSub = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
        }
        pickTexts.addView(pickTitle)
        pickTexts.addView(pickSub)
        pickCard.addView(pickTexts)
        pickBtn = pill("Pick", filled = false) {
            if (!busy) pickImage.launch("image/*")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(40))
        }
        pickCard.addView(pickBtn)
        col.addView(pickCard)

        // Crop adjust (main): frame keeps the exact target ratio;
        // drag to move, pinch / corner to zoom. Live preview
        // below shows exactly what the output will contain.
        col.addView(TextView(this).apply {
            text = "Adjust crop"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(20)
            }
        })
        col.addView(TextView(this).apply {
            text = "Drag to move • pinch to zoom • frame = exact form ratio"
            textSize = 13f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(4)
            }
        })
        cropView = GovtCropView(this).apply {
            background = rounded(AppTheme.bg(Color.parseColor("#EFF8F4")), 16, AppTheme.liteBorder())
            layoutParams = LinearLayout.LayoutParams(-1, dp(320)).apply {
                topMargin = dp(12)
            }
            onCropChanged = { updateLivePreview() }
        }
        col.addView(cropView)
        livePreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            layoutParams = LinearLayout.LayoutParams(-1, dp(220)).apply {
                topMargin = dp(14)
            }
        }
        col.addView(livePreview)
        liveInfo = TextView(this).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8)
            }
        }
        col.addView(liveInfo)

        // Requirement heading.
        col.addView(TextView(this).apply {
            text = "Requirement"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(20)
            }
        })

        widthInput = numberInput(decimal = true)
        heightInput = numberInput(decimal = true)
        col.addView(twoFields("Width", widthInput, "Height", heightInput))

        // Unit chips + exact px summary.
        val unitRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        unitPx = chip("px") { unit = GovtFormEngine.Unit.PX; refresh() }
        unitCm = chip("cm") { unit = GovtFormEngine.Unit.CM; refresh() }
        unitMm = chip("mm") { unit = GovtFormEngine.Unit.MM; refresh() }
        unitRow.addView(unitPx)
        unitRow.addView(unitCm)
        unitRow.addView(unitMm)
        pxSummary = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        unitRow.addView(pxSummary)
        col.addView(unitRow)

        minKbInput = numberInput(decimal = false)
        maxKbInput = numberInput(decimal = false)
        col.addView(twoFields(
            "Min size (KB)", minKbInput, "Max size (KB)", maxKbInput
        ))

        // Format + DPI.
        val fmtRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(14)
            }
        }
        val fmtCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1.4f)
        }
        fmtCol.addView(label("Format"))
        val fmtToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(AppTheme.bg(Color.WHITE), 12, AppTheme.liteBorder())
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply {
                topMargin = dp(6)
            }
        }
        jpgBtn = segment("JPG") { format = GovtFormEngine.OutFormat.JPG; refresh() }
        pngBtn = segment("PNG") { format = GovtFormEngine.OutFormat.PNG; refresh() }
        fmtToggle.addView(jpgBtn)
        fmtToggle.addView(pngBtn)
        fmtCol.addView(fmtToggle)
        fmtRow.addView(fmtCol)

        val dpiCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(14)
            }
        }
        dpiCol.addView(label("DPI (optional)"))
        dpiInput = numberInput(decimal = false).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply {
                topMargin = dp(6)
            }
        }
        dpiCol.addView(dpiInput)
        fmtRow.addView(dpiCol)
        col.addView(fmtRow)

        // Exact output summary card.
        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                AppTheme.bg(Color.parseColor("#DFF3F1")), 14, 0
            )
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(18)
            }
        }
        summaryCard.addView(TextView(this).apply {
            text = "✓"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(Color.parseColor("#00897B")))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        })
        val summaryTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(12)
            }
        }
        summaryTexts.addView(TextView(this).apply {
            text = "Exact output"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        exactSummary = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
        }
        summaryTexts.addView(exactSummary)
        summaryCard.addView(summaryTexts)
        col.addView(summaryCard)

        // Resize button.
        resizeBtn = pill("Resize", filled = true) { startResize() }.apply {
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(-1, dp(56)).apply {
                topMargin = dp(18)
            }
        }
        col.addView(resizeBtn)

        // Result card (hidden until a result exists).
        resultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(AppTheme.bg(Color.WHITE), 16, AppTheme.liteBorder())
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(18)
            }
            visibility = View.GONE
        }
        resultCard.addView(TextView(this).apply {
            text = "Result"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
        })
        resultThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            background = rounded(AppTheme.bg(Color.parseColor("#EFF8F4")), 12, 0)
            layoutParams = LinearLayout.LayoutParams(-1, dp(220)).apply {
                topMargin = dp(12)
            }
        }
        resultCard.addView(resultThumb)
        resultInfo = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.hakunaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        resultCard.addView(resultInfo)
        resultNote = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.hakunaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            }
        }
        resultCard.addView(resultNote)
        saveBtn = pill("Save", filled = true) { saveResult() }.apply {
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(-1, dp(54)).apply {
                topMargin = dp(14)
            }
        }
        resultCard.addView(saveBtn)
        col.addView(resultCard)

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refresh() }
        }
        listOf(widthInput, heightInput, minKbInput, maxKbInput, dpiInput)
            .forEach { it.addTextChangedListener(watcher) }
        return scroll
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

    private fun segment(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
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
                rounded(AppTheme.bg(Color.parseColor("#00897B")), 14, 0)
            } else {
                rounded(
                    AppTheme.bg(Color.WHITE), 12,
                    AppTheme.border(getColor(R.color.hakunaa_teal))
                )
            }
            setTextColor(
                if (filled) Color.WHITE else getColor(R.color.hakunaa_teal_dark)
            )
            setOnClickListener { if (!busy) onClick() }
        }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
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

    private fun refresh() {
        styleSegment(photoTab, mode == GovtFormEngine.Mode.PHOTO)
        styleSegment(signTab, mode == GovtFormEngine.Mode.SIGNATURE)
        signStyleRow.visibility =
            if (mode == GovtFormEngine.Mode.SIGNATURE) View.VISIBLE else View.GONE
        styleSegment(originalTab, !cleanWhite)
        styleSegment(cleanTab, cleanWhite)
        styleChip(unitPx, unit == GovtFormEngine.Unit.PX)
        styleChip(unitCm, unit == GovtFormEngine.Unit.CM)
        styleChip(unitMm, unit == GovtFormEngine.Unit.MM)
        styleSegment(jpgBtn, format == GovtFormEngine.OutFormat.JPG)
        styleSegment(pngBtn, format == GovtFormEngine.OutFormat.PNG)

        if (inputFile == null) {
            pickTitle.text = if (mode == GovtFormEngine.Mode.PHOTO) {
                "Pick your photo"
            } else {
                "Pick your signature"
            }
            pickSub.text = "Tap to choose an image"
            pickBtn.text = "Pick"
        } else {
            pickTitle.text = inputName
            pickSub.text = "$inputW × $inputH px • ${FileUtils.formatSize(inputSize)}"
            pickBtn.text = "Change"
        }

        val w = widthPx()
        val h = heightPx()
        pxSummary.text = if (w != null && h != null) "= $w × $h px" else ""
        val minKb = minKbInput.text.toString().toIntOrNull()
        val maxKb = maxKbInput.text.toString().toIntOrNull()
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
            rounded(AppTheme.bg(Color.parseColor("#00897B")), 11, 0)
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
            rounded(AppTheme.bg(Color.parseColor("#00897B")), 20, 0)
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
        resultCard.visibility = View.GONE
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
        val minKb = minKbInput.text.toString().toIntOrNull()
        val maxKb = maxKbInput.text.toString().toIntOrNull()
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
        resultCard.visibility = View.VISIBLE
        resultCard.post {
            (resultCard.parent as? View)?.let { parent ->
                (parent.parent as? ScrollView)?.smoothScrollTo(
                    0, resultCard.top
                )
            }
        }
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
