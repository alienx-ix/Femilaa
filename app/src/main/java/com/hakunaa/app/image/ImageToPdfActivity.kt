package com.hakunaa.app.image

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.SharedFiles
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.pdf.PdfTools
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.Collections

/**
 * Image to PDF — multiple images (v0.1.132, Batch 16).
 *
 * Professional multi-page flow (iLovePDF / CamScanner style):
 * pick MULTIPLE images at once, see each as a page with a
 * thumbnail, DRAG to reorder pages, add more images, remove a
 * page, pick page size (A4 / Letter) + orientation (Portrait /
 * Landscape), then Create PDF. The PDF itself is built by the
 * existing PdfTools.imageToPdf (one page per image, in order) —
 * no new PDF engine. Pages survive rotation (URIs are saved
 * and re-added on restore).
 */
class ImageToPdfActivity : AppCompatActivity() {

    private data class PageItem(
        val uri: Uri,
        val file: File,
        val name: String,
        val size: Long,
        var thumb: Bitmap? = null,
        var selected: Boolean = true
    )

    private val pages = mutableListOf<PageItem>()
    private lateinit var adapter: PagesAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    private lateinit var tvCount: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var btnCreate: MaterialButton
    private lateinit var optionsBox: LinearLayout
    private lateinit var pagesList: RecyclerView
    private lateinit var bottomBar: LinearLayout
    private lateinit var sizeStep: LinearLayout
    private lateinit var sizeStepList: LinearLayout
    // v0.1.258: "Save Selected" lives in root (pinned to the
    // bottom), not inside sizeStep — user 2026-12-04 09:10 IST:
    // "Save Selected Button Bottom la varanum."
    private lateinit var sizeSaveBtn: MaterialButton
    // v0.1.193: preview at the top of the size step + the
    // currently selected size (tap selects, Save Selected saves).
    private lateinit var sizePreview: ImageView
    private var selectedSizeFile: File? = null
    // v0.1.193: the "Saving…" toast, so it can be cancelled before
    // the Saved dialog appears.
    private var savingToast: Toast? = null
    private var creating = false
    private var saving = false
    /** True when the user chose Leave in the leave dialog
     *  (2026-12-06, audit LOW): the built variants are NOT
     *  deleted on leave — they stay in Cache, as the dialog
     *  promises ("Your unsaved work will be moved to Cache"). */
    private var leavingToCache = false
    /** The 3 built sizes (Normal / Compress / Extreme), for cleanup after save. */
    private var builtVariants = listOf<File>()
    /** The size-step preview bitmap, tracked so it can be recycled
     *  when replaced or when the activity is destroyed (v0.1.260,
     *  audit M-I1 — it was never recycled). */
    private var sizePreviewBitmap: Bitmap? = null

    /** Delete the built size variants (best effort). Called when the
     *  user leaves the size step without saving, and from onDestroy
     *  — the variants are intermediates, not saved results. EXCEPT
     *  on Leave: the leave dialog promises the unsaved work is
     *  moved to Cache, so onDestroy skips this when leavingToCache
     *  is set (2026-12-06, audit LOW). saveChosen() already
     *  deletes the non-chosen variants; this covers the rest. */
    private fun cleanupBuiltVariants() {
        for (file in builtVariants) {
            try { file.delete() } catch (_: Throwable) { }
        }
        builtVariants = emptyList()
        selectedSizeFile = null
    }

    /** Delete built size variants orphaned by a dead instance
     *  (2026-12-06, audit I-M4): the new instance's builtVariants
     *  is empty, so onDestroy cleanup never sees the old files.
     *  Called on restore only when the size step is NOT being
     *  re-shown — a restored size step re-adopts its variants
     *  instead. */
    private fun cleanupOrphanedVariants() {
        val files = try {
            cacheDir.listFiles { f ->
                f.name.startsWith("femilaa_pdf_") && f.name.endsWith(".pdf")
            }.orEmpty()
        } catch (_: Throwable) {
            emptyArray<File>()
        }
        for (file in files) {
            try { file.delete() } catch (_: Throwable) { }
        }
    }

    /** Show a new size-step preview, recycling the previous bitmap. */
    private fun setSizePreviewBitmap(bmp: Bitmap?) {
        val old = sizePreviewBitmap
        sizePreviewBitmap = bmp
        sizePreview.setImageBitmap(bmp)
        sizePreview.visibility = if (bmp != null) View.VISIBLE else View.GONE
        old?.let { try { it.recycle() } catch (_: Throwable) { } }
    }

    /** Recycle the size-step preview bitmap, if one is showing. */
    private fun recycleSizePreview() {
        setSizePreviewBitmap(null)
    }

    override fun onDestroy() {
        // v0.1.260 (audit M-I1): leaving without saving must not
        // orphan the built PDFs in cacheDir. Skipped while a save
        // is in flight — the save thread still needs the file —
        // and on Leave, where the variants stay in Cache by design
        // (2026-12-06, audit LOW).
        if (!saving && !leavingToCache) cleanupBuiltVariants()
        recycleSizePreview()
        // 2026-12-06 (audit P-M6c/C5): drop the in-use marks on
        // the page copies — but not on a config change, where the
        // new instance re-marks them when it re-adds the pages.
        if (!isChangingConfigurations) {
            for (page in pages) {
                try { CacheManager.unmarkInUse(page.file) } catch (_: Throwable) { }
            }
        }
        super.onDestroy()
    }

    /** Page size: "A4" or "Letter". Orientation: "Portrait" or "Landscape". */
    private var pageSize = "A4"
    private var orientation = "Portrait"

    private val sizeChips = mutableListOf<TextView>()
    private val orientationChips = mutableListOf<TextView>()

    // v0.1.176: theme-aware accent — blue when opened from the PDF
    // menu (blueTheme extra), teal when opened from the Image menu.
    private val blueTheme by lazy { intent.getBooleanExtra("blueTheme", false) }
    private fun accent() = getColor(if (blueTheme) R.color.femilaa_blue else R.color.femilaa_teal)
    private fun accentBg() = AppTheme.bg(if (blueTheme) 0xFFF5F8FF.toInt() else 0xFFE0F2F1.toInt())

    private val pickMultiple =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            if (uris.isNotEmpty()) addUris(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_background))
        }
        // Top bar: X + title.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (8 * density).toInt(), 0,
                (16 * density).toInt(), 0
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (56 * density).toInt()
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
        close.setOnClickListener {
            // v0.1.260 (audit L-I6): on the SIZE step the top X
            // behaves like system Back — back to the pages step,
            // NOT out of the tool. Only from the pages step does
            // it ask "Leave this tool?" and exit.
            if (sizeStep.visibility == View.VISIBLE) showPagesStep()
            else attemptLeave { finish() }
        }
        val title = TextView(this).apply {
            text = "Image to PDF"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding((12 * density).toInt(), 0, 0, 0)
        }
        topBar.addView(close)
        topBar.addView(title)
        root.addView(topBar)

        // Options: page size + orientation.
        optionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (16 * density).toInt(), (4 * density).toInt(),
                (16 * density).toInt(), 0
            )
        }
        optionsBox.addView(optionRow("Page size", listOf("A4", "Letter"), sizeChips) {
            pageSize = it
            paintChips()
        })
        optionsBox.addView(optionRow("Orientation", listOf("Portrait", "Landscape"), orientationChips) {
            orientation = it
            paintChips()
        })
        root.addView(optionsBox)

        // Page count + drag hint.
        tvCount = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(
                (16 * density).toInt(), (12 * density).toInt(),
                (16 * density).toInt(), (4 * density).toInt()
            )
        }
        root.addView(tvCount)

        // Pages list — drag to reorder.
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ImageToPdfActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setPadding(
                (16 * density).toInt(), 0,
                (16 * density).toInt(), (8 * density).toInt()
            )
            clipToPadding = false
        }
        adapter = PagesAdapter()
        list.adapter = adapter
        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                Collections.swap(pages, from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                // Renumber every row after a drag (Page N is
                // position-based, so the displaced rows need a
                // fresh bind too).
                adapter.notifyDataSetChanged()
                refreshState()
            }
        })
        itemTouchHelper.attachToRecyclerView(list)
        pagesList = list
        root.addView(list)

        // Empty state.
        tvEmpty = TextView(this).apply {
            text = "No pages yet — tap Add images to pick photos"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(
                (16 * density).toInt(), (32 * density).toInt(),
                (16 * density).toInt(), 0
            )
            visibility = View.GONE
        }
        root.addView(tvEmpty)

        // In-screen size step (v0.1.153, Fix #20): the old
        // 3-size chooser was a Dialog over the pages — now it is
        // an in-screen step. Hidden until Create PDF builds the
        // three sizes.
        sizeStep = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(
                (16 * density).toInt(), (12 * density).toInt(),
                (16 * density).toInt(), 0
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        sizeStep.addView(TextView(this).apply {
            text = "Choose PDF size"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        sizeStep.addView(TextView(this).apply {
            text = "Tap a size to select it, then press Save Selected."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
        })
        // v0.1.193: a preview of the first page at the top of the
        // size step, like every other PDF tool screen shows.
        // v0.1.259 (user 2026-12-04 10:29 IST: "Nama Professional
        // Thumnali style laye pothum preview ku"): a centred
        // PROFESSIONAL THUMBNAIL — fixed 200x260dp, rounded
        // corners, FITs the whole image (no crop). NOT the
        // full-width dynamic-height preview (reverted) and NOT the
        // old 200px thumb blown up in a thin CENTER_CROP strip.
        sizePreview = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                (200 * density).toInt(), (260 * density).toInt()
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                // v0.1.259 (user 2026-12-04 10:32 IST: "Preview ku
                // apro space vitanum"): space AFTER the preview,
                // before the size rows (was 8dp).
                bottomMargin = (20 * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(getColor(R.color.femilaa_surface))
            }
            clipToOutline = true
        }
        sizeStep.addView(sizePreview)
        sizeStepList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        sizeStep.addView(sizeStepList)
        // v0.1.259 (user 2026-12-04 10:34 IST: "back pages.
        // Remove panitu"): the "Back to pages" link is GONE —
        // system Back now goes to the previous page instead (see
        // the back callback below).
        // v0.1.193: "Save Selected" — the ONLY button that saves.
        // Tapping a size card only selects it.
        // v0.1.258: pinned to the BOTTOM of the screen (added to
        // root after sizeStep, not inside sizeStep) — user
        // 2026-12-04 09:10 IST: "Save Selected Button Bottom la
        // varanum." Hidden on the pages step, shown on the size step.
        val sizeSave = MaterialButton(this).apply {
            text = "Save Selected"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(accent())
            cornerRadius = (12 * density).toInt()
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (56 * density).toInt()
            ).apply {
                setMargins((16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
            }
        }
        sizeSave.setOnClickListener {
            val file = selectedSizeFile
            if (file == null) {
                Toast.makeText(this, "Tap a size to select it first", Toast.LENGTH_SHORT).show()
            } else {
                saveChosen(file)
            }
        }
        sizeSaveBtn = sizeSave
        root.addView(sizeStep)
        // Save AFTER sizeStep in root order, so it sits at the
        // very bottom (sizeStep has weight 1 and fills the space
        // above it). Before bottomBar, which is hidden in this step.
        root.addView(sizeSave)

        // Bottom bar: Add images / Create PDF.
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(
                (16 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), (16 * density).toInt()
            )
        }
        val addBtn = MaterialButton(this).apply {
            text = "Add images"
            setTextColor(accent())
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
            strokeColor = ColorStateList.valueOf(accent())
            strokeWidth = (2 * density).toInt()
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (56 * density).toInt(), 1f
            ).apply { marginEnd = (6 * density).toInt() }
        }
        addBtn.setOnClickListener { pickMultiple.launch("image/*") }
        btnCreate = MaterialButton(this).apply {
            text = "Create PDF"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList = ColorStateList.valueOf(accent())
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (56 * density).toInt(), 1f
            ).apply { marginStart = (6 * density).toInt() }
        }
        btnCreate.setOnClickListener { createPdf() }
        bottomBar.addView(addBtn)
        bottomBar.addView(btnCreate)
        this.bottomBar = bottomBar
        root.addView(bottomBar)

        setContentView(root)
        // Status bar (v0.1.133, Batch 17): setup AFTER
        // setContentView — calling it before meant the content
        // view did not exist yet, so the inset padding was never
        // applied and the header overlapped the status bar.
        StatusBar.setup(this, true)
        // v0.1.155, Fix #41: Back inside this tool asks "Leave?"
        // first (Image Tools style), like every other PDF tool.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // v0.1.259 (user 2026-12-04 10:34 IST: "main aa inga
                // irunthu back vantha Tool close ila... Previous
                // page ku ponum"): Back from the SIZE step goes to
                // the PREVIOUS page (pages step), NOT out of the
                // tool. Only Back from the pages step asks "Leave?"
                // and closes.
                if (sizeStep.visibility == View.VISIBLE) {
                    showPagesStep()
                } else {
                    attemptLeave { finish() }
                }
            }
        })
        paintChips()

        // Restore pages after rotation, else open the picker
        // straight away (the old flow picked immediately too).
        // 2026-12-06 (audit I-M4): the size/orientation choice
        // and the page selection come back too, and the size step
        // is re-shown once the pages are back (addUris' callback)
        // if its variant files still exist. Variants orphaned by
        // the dead instance are deleted when the size step is not
        // being restored.
        pageSize = savedInstanceState?.getString("page_size") ?: pageSize
        orientation = savedInstanceState?.getString("orientation") ?: orientation
        paintChips()
        val restored = savedInstanceState?.getStringArrayList("page_uris")
        val restoredSelection = savedInstanceState?.getStringArrayList("selected_uris")?.toSet()
        val inSizeStep = savedInstanceState?.getBoolean("in_size_step", false) == true
        val savedVariants = savedInstanceState?.getStringArrayList("built_variant_paths").orEmpty()
        val savedSelectedPath = savedInstanceState?.getString("selected_size_path")
        if (!restored.isNullOrEmpty()) {
            addUris(restored.map { Uri.parse(it) }, selection = restoredSelection) {
                if (inSizeStep) restoreSizeStep(savedVariants, savedSelectedPath)
            }
        } else {
            if (inSizeStep) restoreSizeStep(savedVariants, savedSelectedPath)
            else if (savedInstanceState == null) {
                root.post { pickMultiple.launch("image/*") }
            }
        }
        if (savedInstanceState != null && !inSizeStep) cleanupOrphanedVariants()
        refreshState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList("page_uris", ArrayList(pages.map { it.uri.toString() }))
        // 2026-12-06 (audit I-M4): the old save kept only the page
        // list — selection, page size/orientation and the size step
        // were all lost on process death.
        outState.putStringArrayList(
            "selected_uris",
            ArrayList(pages.filter { it.selected }.map { it.uri.toString() })
        )
        outState.putString("page_size", pageSize)
        outState.putString("orientation", orientation)
        val inSizeStep = sizeStep.visibility == View.VISIBLE
        outState.putBoolean("in_size_step", inSizeStep)
        if (inSizeStep) {
            outState.putStringArrayList(
                "built_variant_paths",
                ArrayList(builtVariants.map { file ->
                    val name = when {
                        file.name.contains("_normal_") -> "Normal"
                        file.name.contains("_compress_") -> "Compress"
                        else -> "Extreme"
                    }
                    "$name\u0001${file.absolutePath}"
                })
            )
            selectedSizeFile?.let { outState.putString("selected_size_path", it.absolutePath) }
        }
    }

    /** Re-show the size step after process death (2026-12-06,
     *  audit I-M4): only when the pages are back AND the built
     *  variant files still exist. Otherwise the variants are
     *  orphans — delete them and stay on the pages step. */
    private fun restoreSizeStep(savedVariants: List<String>, selectedPath: String?) {
        if (pages.isEmpty()) {
            for (entry in savedVariants) {
                val path = entry.substringAfter("\u0001", "")
                if (path.isNotEmpty()) {
                    try { File(path).delete() } catch (_: Throwable) { }
                }
            }
            return
        }
        val built = savedVariants.mapNotNull { entry ->
            val parts = entry.split("\u0001")
            if (parts.size != 2) return@mapNotNull null
            val file = File(parts[1])
            if (!file.exists() || file.length() == 0L) return@mapNotNull null
            parts[0] to file
        }
        if (built.isEmpty()) return
        builtVariants = built.map { it.second }
        showSizeChooser(built, preselect = selectedPath?.let { File(it) })
    }

    /** One options row: a small label + selectable pills. */
    private fun optionRow(
        label: String,
        options: List<String>,
        chips: MutableList<TextView>,
        onPick: (String) -> Unit
    ): LinearLayout {
        val density = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                (104 * density).toInt(),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })
        chips.clear()
        for (option in options) {
            val chip = TextView(this).apply {
                text = option
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(
                    (16 * density).toInt(), (9 * density).toInt(),
                    (16 * density).toInt(), (9 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * density).toInt() }
            }
            chip.setOnClickListener { onPick(option) }
            chips.add(chip)
            row.addView(chip)
        }
        return row
    }

    /** Paint both chip rows for the current page size + orientation. */
    private fun paintChips() {
        val density = resources.displayMetrics.density
        val defs = listOf(
            sizeChips to listOf("A4", "Letter") to pageSize,
            orientationChips to listOf("Portrait", "Landscape") to orientation
        )
        for ((pair, current) in defs) {
            val (chips, options) = pair
            for ((i, chip) in chips.withIndex()) {
                val selected = options[i] == current
                chip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 20f * density
                    if (selected) setColor(accent())
                    else {
                        setColor(getColor(R.color.femilaa_surface))
                        setStroke((1 * density).toInt(), accent())
                    }
                }
                chip.setTextColor(
                    if (selected) getColor(android.R.color.white)
                    else accent()
                )
            }
        }
    }

    /** Add picked URIs as pages (skips ones already listed).
     *  2026-12-06 (audit I-M5): a failed copy used to become a
     *  phantom page — the PageItem was added even when the copy
     *  failed (null / 0 bytes), then silently dropped from the
     *  built PDF. Now each URI is checked (exists + non-empty),
     *  failures are skipped and counted, and the toast names the
     *  count. One throwing URI no longer discards the pages
     *  already built — the partial adds are posted before any
     *  failure message. [selection] restores the saved selection
     *  after process death (null = all selected, the default);
     *  [onDone] runs after the adds are posted. */
    private fun addUris(
        uris: List<Uri>,
        selection: Set<String>? = null,
        onDone: (() -> Unit)? = null
    ) {
        val fresh = uris.filter { uri -> pages.none { it.uri == uri } }
        if (fresh.isEmpty()) {
            onDone?.invoke()
            return
        }
        Toast.makeText(this, "Adding ${fresh.size} image(s)…", Toast.LENGTH_SHORT).show()
        Thread {
            val added = mutableListOf<PageItem>()
            var failed = 0
            for ((i, uri) in fresh.withIndex()) {
                try {
                    // Best effort: keep the URI readable if the
                    // activity is recreated (e.g. process death).
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Throwable) { }
                    // The source fix (2026-12-06, audit I-H7):
                    // copyUriToCache returns null when the source
                    // cannot be read — never adopt a stale file.
                    val file = FileUtils.copyUriToCache(
                        this, uri, "pdf_page_${System.currentTimeMillis()}_$i"
                    )
                    if (file == null || !file.exists() || file.length() == 0L) {
                        failed++
                        continue
                    }
                    val name = FileUtils.fileName(contentResolver, uri)
                    val size = FileUtils.fileSize(contentResolver, uri)
                    val thumb = decodeThumb(file)
                    // P-M6(c)/C5: protect the page copy from
                    // cleanExpired while the job is open.
                    try { CacheManager.markInUse(file) } catch (_: Throwable) { }
                    val item = PageItem(uri, file, name, size, thumb)
                    if (selection != null) item.selected = selection.contains(uri.toString())
                    added.add(item)
                } catch (_: Throwable) {
                    failed++
                }
            }
            runOnUiThread {
                if (added.isNotEmpty()) {
                    val start = pages.size
                    pages.addAll(added)
                    adapter.notifyItemRangeInserted(start, added.size)
                    refreshState()
                }
                if (failed > 0) {
                    Toast.makeText(
                        this,
                        "Couldn't add $failed image${if (failed == 1) "" else "s"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                onDone?.invoke()
            }
        }.start()
    }

    /** Small EXIF-aware thumbnail (~200px) for a page row.
     *  2026-12-06 (audit I-H11): the old hand-rolled decode only
     *  rotated (90/180/270) and ignored mirrored orientations
     *  (2, 4, 5, 7) — front-camera selfies showed flipped. The
     *  shared EXIF-aware decode handles mirrors too. */
    private fun decodeThumb(file: File): Bitmap? {
        return try {
            FileUtils.decodeBitmapWithExif(file.absolutePath, 200)
        } catch (_: Throwable) {
            null
        }
    }

    /** Page count, empty state, Create button. */
    private fun refreshState() {
        val selected = pages.count { it.selected }
        tvCount.text = if (pages.isEmpty()) "" else
            "${pages.size} page${if (pages.size == 1) "" else "s"}  •  $selected selected  •  Tap a page to select, long-press to drag"
        tvEmpty.visibility = if (pages.isEmpty()) View.VISIBLE else View.GONE
        btnCreate.isEnabled = selected > 0 && !creating
    }

    /** Switch between the pages step and the in-screen size step. */
    private fun showSizeStep() {
        optionsBox.visibility = View.GONE
        tvCount.visibility = View.GONE
        pagesList.visibility = View.GONE
        tvEmpty.visibility = View.GONE
        bottomBar.visibility = View.GONE
        sizeStep.visibility = View.VISIBLE
        sizeSaveBtn.visibility = View.VISIBLE
    }

    private fun showPagesStep() {
        sizeStep.visibility = View.GONE
        sizeSaveBtn.visibility = View.GONE
        // v0.1.260 (audit M-I1): leaving the size step discards
        // the built variants — they were built for this size step
        // only, and Create PDF rebuilds them. Otherwise the three
        // PDFs sat orphaned in cacheDir forever.
        cleanupBuiltVariants()
        recycleSizePreview()
        optionsBox.visibility = View.VISIBLE
        tvCount.visibility = View.VISIBLE
        pagesList.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        refreshState()
    }

    /** Create PDF — but do NOT save directly (v0.1.133, Batch
     *  17). Like the scanner export, build all 3 sizes up front
     *  (Normal / Compress / Extreme) on the chosen page, show
     *  each with its real file size, and let the user choose one
     *  to save. */
    private fun createPdf() {
        if (creating || saving || pages.isEmpty()) return
        creating = true
        refreshState()
        Toast.makeText(this, "Preparing sizes…", Toast.LENGTH_SHORT).show()
        val files = pages.filter { it.selected }.map { it.file }
        if (files.isEmpty()) {
            creating = false
            refreshState()
            Toast.makeText(this, "Select at least one image", Toast.LENGTH_SHORT).show()
            return
        }
        val base = if (pageSize == "Letter") PDRectangle.LETTER else PDRectangle.A4
        val rect = if (orientation == "Landscape") {
            PDRectangle(base.height, base.width)
        } else {
            base
        }
        Thread {
            try {
                val stamp = System.currentTimeMillis()
                val variants = listOf(
                    "Normal" to File(cacheDir, "femilaa_pdf_normal_$stamp.pdf"),
                    "Compress" to File(cacheDir, "femilaa_pdf_compress_$stamp.pdf"),
                    "Extreme" to File(cacheDir, "femilaa_pdf_extreme_$stamp.pdf")
                )
                val done = mutableListOf<Pair<String, File>>()
                // 2026-12-06 (audit I-M5): imageToPdfQuality now
                // returns ImagePdfResult(ok, skipped) — a page that
                // cannot be decoded is skipped inside the build,
                // and the caller must say so instead of silently
                // shipping a PDF missing a page.
                val skipped = mutableListOf<String>()
                for ((name, file) in variants) {
                    val result = when (name) {
                        "Normal" -> PdfTools.imageToPdfQuality(files, file, Int.MAX_VALUE, 0.95f, rect)
                        "Compress" -> PdfTools.imageToPdfQuality(files, file, 2000, 0.8f, rect)
                        else -> PdfTools.imageToPdfQuality(files, file, 1200, 0.6f, rect)
                    }
                    if (result.ok && file.exists()) done.add(name to file)
                    skipped.addAll(result.skipped)
                }
                val skippedDistinct = skipped.distinct()
                runOnUiThread {
                    creating = false
                    refreshState()
                    if (done.isEmpty()) {
                        Toast.makeText(this, "Failed — try again", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    builtVariants = done.map { it.second }
                    if (skippedDistinct.isNotEmpty()) {
                        val n = skippedDistinct.size
                        Toast.makeText(
                            this,
                            "$n page${if (n == 1) "" else "s"} couldn't be added to the PDF",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    showSizeChooser(done)
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    creating = false
                    refreshState()
                    Toast.makeText(this, "Failed — try again", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** Size step (in-screen, v0.1.153): one row per built size,
     *  with its real file size. v0.1.193: tapping a row only
     *  SELECTS it (checkmark + highlighted border, Normal
     *  selected by default) — only "Save Selected" saves. A
     *  preview of the first page sits at the top. */
    private fun showSizeChooser(built: List<Pair<String, File>>, preselect: File? = null) {
        val density = resources.displayMetrics.density
        val notes = mapOf(
            // v0.1.358 (M4, label only): Normal decode is
            // bounded at 5000px for memory — say so honestly.
            "Normal" to "Full quality (up to 5000 px) — largest file",
            "Compress" to "Balanced — crisp at print size",
            "Extreme" to "Smallest file — for sharing"
        )
        sizeStepList.removeAllViews()
        // Default selection: Normal (the first built size).
        // 2026-12-06 (audit I-M4): on restore, the previously
        // selected size wins when it is still one of the built
        // variants.
        selectedSizeFile = preselect?.takeIf { wanted -> built.any { it.second == wanted } }
            ?: built.firstOrNull()?.second
        val rowViews = mutableListOf<LinearLayout>()
        fun paintSizeRows() {
            for ((index, row) in rowViews.withIndex()) {
                val isSelected = built.getOrNull(index)?.second == selectedSizeFile
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(getColor(R.color.femilaa_surface))
                    if (isSelected) {
                        setStroke((2 * density).toInt(), accent())
                    } else {
                        setStroke((1 * density).toInt(), getColor(R.color.femilaa_outline))
                    }
                }
            }
        }
        for ((name, file) in built) {
            // v0.1.259 (user 2026-12-04 10:34 IST: "File Size...
            // Top Bottom center panitu"): the row is now HORIZONTAL
            // (gravity CENTER_VERTICAL) — left = name + note
            // stacked, right = size + View pill. Both sit at the
            // row's vertical centre, so the File Size is centred
            // top-to-bottom (it used to sit on the top line with
            // the name).
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (16 * density).toInt(), (14 * density).toInt(),
                    (16 * density).toInt(), (14 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    // v0.1.259 (user 2026-12-04 10:33 IST: "3 rows um
                    // ottti ilaa.. Professional a anga space
                    // management"): SMALL professional gap between
                    // the 3 rows — NOT stuck together (0 was
                    // wrong), NOT a big gap (14dp was wrong). The
                    // bigger space stays AFTER the preview
                    // (sizePreview bottomMargin 20dp).
                    topMargin = (8 * density).toInt()
                }
                isClickable = true
                isFocusable = true
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            left.addView(TextView(this).apply {
                text = name
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            })
            left.addView(TextView(this).apply {
                text = notes[name] ?: ""
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(0, (2 * density).toInt(), 0, 0)
            })
            row.addView(left)
            row.addView(TextView(this).apply {
                text = FileUtils.formatSize(file.length())
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(accent())
            })
            // v0.1.258: View pill — opens this size's PDF in the
            // default viewer (direct open, no chooser), so the
            // user can check it before saving. User 2026-12-04
            // 09:10 IST: "Image to pdf tool la, View Button um
            // venum." Tapping View does NOT select the row (the
            // pill consumes the tap, like the Organize rows).
            val viewPill = TextView(this).apply {
                text = "View"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(accent())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(getColor(R.color.femilaa_surface))
                    setStroke((1 * density).toInt(), accent())
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (28 * density).toInt()
                ).apply { marginStart = (8 * density).toInt() }
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                isClickable = true
                isFocusable = true
            }
            viewPill.setOnClickListener {
                // v0.1.363: background share preparation.
                SharedFiles.uriForAsync(this, file) { uri ->
                    if (!isAlive()) return@uriForAsync
                    try {
                        if (uri == null) throw IllegalStateException()
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/pdf")
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(intent)
                    } catch (_: Throwable) {
                        Toast.makeText(this, "No PDF viewer found", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            row.addView(viewPill)
            row.setOnClickListener {
                selectedSizeFile = file
                paintSizeRows()
            }
            rowViews.add(row)
            sizeStepList.addView(row)
        }
        paintSizeRows()
        // Preview of the first selected image at the top.
        // v0.1.259 (user 2026-12-04: "Thumbnail worst a irku, need
        // professional fix" + 10:29 IST: "Nama Professional
        // Thumnali style laye pothum preview ku"): the old preview
        // showed the ~200px page-row thumb, blown up full-width
        // and CENTER_CROPped into a thin slice — blurry and
        // unrecognisable. Now it loads the FULL-RES image into the
        // centred professional thumbnail box (200x260dp, FIT, no
        // crop) — sharp and clean.
        val firstPage = pages.firstOrNull { it.selected } ?: pages.firstOrNull()
        if (firstPage != null) {
            try {
                // v0.1.260 (audit H10): the thumbnail box is 200x260dp —
                // decode capped at 512px, not full-res (a 50 MP photo
                // decoded at full res is ~200 MB and crashes the app).
                val bmp = FileUtils.decodeBitmapWithExif(firstPage.file.absolutePath, 512)
                // v0.1.260 (audit M-I1): track + recycle the old
                // preview bitmap instead of leaking one per rebuild.
                setSizePreviewBitmap(bmp)
            } catch (_: Throwable) {
                setSizePreviewBitmap(null)
            }
        } else {
            setSizePreviewBitmap(null)
        }
        showSizeStep()
    }

    /** Save the chosen size to Documents (prevents double taps). */
    private fun saveChosen(chosen: File) {
        if (saving) return
        saving = true
        // v0.1.193: keep the toast so it can be cancelled before
        // the Saved dialog appears (it used to linger on top of it).
        savingToast?.cancel()
        savingToast = Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).apply { show() }
        Thread {
            try {
                val savedUri = MediaStoreSaver.save(
                    this, chosen, MediaStoreSaver.Kind.DOCUMENT, chosen.name
                )
                // Drop the other built sizes (best effort).
                for (file in builtVariants) {
                    if (file != chosen) {
                        try { file.delete() } catch (_: Throwable) { }
                    }
                }
                runOnUiThread {
                    if (savedUri != null) {
                        savingToast?.cancel()
                        savingToast = null
                        // v0.1.260 (audit M-I1): the save is done, so
                        // onDestroy may now clean up the built
                        // variants (including this cache copy — the
                        // published MediaStore copy is what matters).
                        saving = false
                        showSavedDialog(chosen, savedUri)
                    } else {
                        saving = false
                        Toast.makeText(
                            this, "Done, but couldn't save — please try again",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    saving = false
                    Toast.makeText(this, "Failed — try again", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** Professional Saved dialog (v0.1.153, Fix #20): green check
     *  + file name + location/size + Open / Share / Done. The old
     *  flow just toasted and closed the screen. */
    /** Leave confirmation (v0.1.155, Fix #41): the SAME
     * "Leave this tool?" dialog Image Tools shows — "!" in a teal
     * circle, "Your unsaved work will be moved to Cache.", Cancel
     * (outline) / Leave (filled teal). Cancel stays; Leave runs
     * [onLeave]. (2026-12-06, audit LOW: the old wording said the
     * work "will be discarded" and cleanupBuiltVariants deleted
     * the unsaved tiers — now Leave keeps them in Cache, matching
     * the global v0.1.257 rule and PdfToolsActivity's wording.) */
    private fun isAlive(): Boolean = !isDestroyed && !isFinishing

    private fun attemptLeave(onLeave: () -> Unit) {
        if (!isAlive()) return
        val density = resources.displayMetrics.density
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), 0, (20 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke((1 * density).toInt().coerceAtLeast(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(
                (20 * density).toInt(), (20 * density).toInt(),
                (20 * density).toInt(), (20 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = TextView(this).apply {
            text = "!"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(accent())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentBg().toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(), (40 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Leave this tool?"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (12 * density).toInt() }
        }
        headerRow.addView(icon)
        headerRow.addView(title)
        val message = TextView(this).apply {
            text = "Your unsaved work will be moved to Cache."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (20 * density).toInt() }
        }
        fun leavePill(text: String, filled: Boolean, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = (12 * density).toInt().toFloat()
                    if (filled) {
                        setColor(accent())
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke((1 * density).toInt(), accent())
                    }
                }
                setTextColor(if (filled) Color.WHITE else accent())
                setOnClickListener { onClick() }
            }
        }
        val btnCancel = leavePill("Cancel", false) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, (52 * density).toInt(), 1f
            ).apply { marginEnd = (8 * density).toInt() }
        }
        val btnLeave = leavePill("Leave", true) {
            dialog.dismiss()
            // 2026-12-06 (audit LOW): Leave keeps the built
            // variants in Cache (onDestroy must not delete them).
            leavingToCache = true
            onLeave()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, (52 * density).toInt(), 1f
            ).apply { marginStart = (8 * density).toInt() }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnLeave)
        card.addView(headerRow)
        card.addView(message)
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.setCancelable(true)
        dialog.show()
    }

    private fun showSavedDialog(file: File, uri: Uri) {
        if (!isAlive()) return
        val density = resources.displayMetrics.density
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(false)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * density
                setColor(getColor(R.color.femilaa_surface))
                setStroke((1 * density).toInt().coerceAtLeast(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            elevation = 8f * density
            clipToOutline = true
            setPadding(
                (24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (16 * density).toInt()
            )
        }
        val check = TextView(this).apply {
            text = "✓"
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(android.R.color.white))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(0xFF2E7D32.toInt()))
            }
            layoutParams = LinearLayout.LayoutParams(
                (56 * density).toInt(), (56 * density).toInt()
            )
        }
        card.addView(check)
        card.addView(TextView(this).apply {
            text = "Saved"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, (2 * density).toInt())
        })
        card.addView(TextView(this).apply {
            text = file.name
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            // v0.1.193: long names used to wrap mid-word — at most
            // 2 lines, then "…" at the end.
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        card.addView(TextView(this).apply {
            text = "Documents/Femilaa  •  ${FileUtils.formatSize(file.length())}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
        })
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val openBtn = TextView(this).apply {
            text = "Open"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accent())
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
            isClickable = true
            isFocusable = true
        }
        openBtn.setOnClickListener {
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/pdf")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            } catch (_: Throwable) {
                Toast.makeText(this, "No PDF viewer found", Toast.LENGTH_SHORT).show()
            }
        }
        val shareBtn = TextView(this).apply {
            text = "Share"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accent())
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
            isClickable = true
            isFocusable = true
        }
        shareBtn.setOnClickListener {
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(android.content.Intent.createChooser(intent, "Share PDF"))
            } catch (_: Throwable) { }
        }
        val doneBtn = TextView(this).apply {
            text = "Done"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(android.R.color.white))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * density
                setColor(accent())
            }
            gravity = Gravity.CENTER
            setPadding((20 * density).toInt(), (12 * density).toInt(), (20 * density).toInt(), (12 * density).toInt())
            isClickable = true
            isFocusable = true
        }
        doneBtn.setOnClickListener {
            dialog.dismiss()
            finish()
        }
        btnRow.addView(openBtn)
        btnRow.addView(shareBtn)
        btnRow.addView(doneBtn)
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        // v0.1.193: full-width dialog with side margins (the outer
        // padding is the margin) — the old WRAP_CONTENT width was
        // too narrow for long file names.
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** One page row: drag handle + thumbnail + Page N / name • size + remove. */
    private inner class PagesAdapter : RecyclerView.Adapter<PagesAdapter.PageHolder>() {

        inner class PageHolder(val row: View) : RecyclerView.ViewHolder(row) {
            val dragHandle: TextView = row.findViewWithTag("drag")!!
            val thumb: ImageView = row.findViewWithTag("thumb")!!
            val title: TextView = row.findViewWithTag("title")!!
            val sub: TextView = row.findViewWithTag("sub")!!
            val check: TextView = row.findViewWithTag("check")!!
            val remove: ImageView = row.findViewWithTag("remove")!!
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val density = parent.context.resources.displayMetrics.density
            val card = MaterialCardView(parent.context).apply {
                radius = 12f * density
                cardElevation = 2f * density
                setCardBackgroundColor(getColor(R.color.femilaa_surface))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
            }
            val inner = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (8 * density).toInt(), (10 * density).toInt(),
                    (8 * density).toInt(), (10 * density).toInt()
                )
            }
            val drag = TextView(parent.context).apply {
                text = "⋮⋮"
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text_secondary))
                gravity = Gravity.CENTER
                tag = "drag"
                setPadding(
                    (8 * density).toInt(), (8 * density).toInt(),
                    (4 * density).toInt(), (8 * density).toInt()
                )
            }
            inner.addView(drag)
            val thumbIv = ImageView(parent.context).apply {
                tag = "thumb"
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(getColor(R.color.femilaa_outline))
                    cornerRadius = 8f * density
                }
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(
                    (64 * density).toInt(), (64 * density).toInt()
                ).apply { marginEnd = (12 * density).toInt() }
            }
            inner.addView(thumbIv)
            val textCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            textCol.addView(TextView(parent.context).apply {
                tag = "title"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            })
            textCol.addView(TextView(parent.context).apply {
                tag = "sub"
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, (2 * density).toInt(), 0, 0)
            })
            inner.addView(textCol)
            // Selection badge (v0.1.153, Fix #20): teal ✓ when the
            // page is selected, grey ring when it is not.
            val checkTv = TextView(parent.context).apply {
                tag = "check"
                text = "✓"
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    (28 * density).toInt(), (28 * density).toInt()
                ).apply { marginEnd = (8 * density).toInt() }
            }
            inner.addView(checkTv)
            val removeIv = ImageView(parent.context).apply {
                tag = "remove"
                setImageResource(R.drawable.ic_close)
                setColorFilter(getColor(R.color.femilaa_text_secondary))
                setPadding(
                    (8 * density).toInt(), (8 * density).toInt(),
                    (8 * density).toInt(), (8 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    (40 * density).toInt(), (40 * density).toInt()
                )
            }
            inner.addView(removeIv)
            card.addView(inner)
            return PageHolder(card)
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val page = pages[position]
            // First row has no top margin — the rest get 8dp.
            val density = holder.row.resources.displayMetrics.density
            (holder.row.layoutParams as RecyclerView.LayoutParams).apply {
                topMargin = if (position == 0) 0 else (8 * density).toInt()
            }
            holder.title.text = "Page ${position + 1}"
            holder.sub.text = "${page.name} • ${FileUtils.formatSize(page.size)}"
            if (page.thumb != null) holder.thumb.setImageBitmap(page.thumb)
            // Selection state: unselected pages are dimmed.
            val density2 = holder.row.resources.displayMetrics.density
            holder.row.alpha = if (page.selected) 1f else 0.45f
            holder.check.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (page.selected) {
                    setColor(accent())
                } else {
                    setColor(getColor(R.color.femilaa_surface))
                    setStroke((1 * density2).toInt(), getColor(R.color.femilaa_outline))
                }
            }
            holder.check.setTextColor(
                if (page.selected) getColor(android.R.color.white)
                else getColor(R.color.femilaa_text_secondary)
            )
            // Tap the card to select / deselect (drag handle and
            // remove keep their own actions).
            holder.row.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                pages[pos].selected = !pages[pos].selected
                notifyItemChanged(pos)
                refreshState()
            }
            holder.dragHandle.isClickable = true
            holder.dragHandle.setOnClickListener { }
            holder.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    itemTouchHelper.startDrag(holder)
                }
                false
            }
            holder.remove.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                // 2026-12-06 (audit P-M6c/C5): a removed page no
                // longer needs its in-use protection.
                val removed = pages.removeAt(pos)
                try { CacheManager.unmarkInUse(removed.file) } catch (_: Throwable) { }
                removed.thumb?.recycle()
                notifyItemRemoved(pos)
                notifyDataSetChanged()
                refreshState()
            }
        }

        override fun getItemCount(): Int = pages.size
    }
}
