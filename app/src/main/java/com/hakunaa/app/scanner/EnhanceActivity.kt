package com.hakunaa.app.scanner

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.femilaa.app.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.hakunaa.app.core.StatusBar

/**
 * Enhance screen — the CamScanner-style enhance step after crop.
 *
 * - The straightened page, with an editable document name
 *   ("Femilaa 11-12-2026 19.53" style).
 * - Filter thumbnails: Original, Lighten, Enhance, No Shadow, B&W…
 *   Tap one to preview it on the page — and an Adjust panel
 *   opens below the filters (Brightness / Contrast / Sharpness),
 *   the way professional apps do it.
 * - Batch: swipe the page left / right to move between pages
 *   ("2 / 4" in the top bar); each page keeps its own filter.
 *   "Apply to all pages" (ticked by default for a batch) puts
 *   the current page's filter on every page on save; unticked,
 *   each page keeps the filter picked for it.
 * - Crop (bottom bar, next to Adjust): re-crop the current
 *   page from the Filter section.
 * - Rotate (was "Left", renamed v0.1.82).
 * - Draw (v0.1.82): freehand markup on the page — pen
 *   colours + sizes, Undo, Clear. The drawing is saved onto
 *   the page.
 * - Sign (v0.1.82): draw a signature in a pad, then drag it
 *   to where it belongs on the page. It is saved onto the page.
 * - The green checkmark saves the page with the chosen filter.
 *
 * The preview is a downsampled copy (≤1200 px), so picking a
 * filter or moving a slider updates at once; the save always
 * uses the full-resolution page. Not here (and not possible
 * offline): Extract Text (OCR) and To Word — those are cloud
 * features in CamScanner.
 */
class EnhanceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_ENHANCED_PATH = "enhanced_path"
        const val EXTRA_PAGE_PATHS = "page_paths"
        // Start with "Apply to all pages" already ticked — the
        // batch end step, where one filter choice covers the
        // whole batch.
        const val EXTRA_APPLY_ALL_CHECKED = "apply_all_checked"
        // The confirm button's label (v0.1.76): "Continue" when
        // opened from the Batch thumbnail (it returns to the
        // camera to keep capturing), "Finish" everywhere else
        // (Done / Single / Book — it goes on to Preview /
        // Export). Defaults to "Finish" when not given.
        const val EXTRA_CONFIRM_LABEL = "confirm_label"
        // Two Enhance modes (v0.1.96): true when opened from
        // the Batch thumbnail (review — the user may go back
        // to the camera and capture more), false when opened
        // from the Export button (going forward to export).
        // Thumbnail mode shows the left back-arrow and hides
        // Adjust from the bar (it lives on the selected
        // filter); Export mode hides the back-arrow and shows
        // Adjust in the bar. Defaults to false (Export).
        const val EXTRA_FROM_THUMBNAIL = "from_thumbnail"
        // The enhanced file for EVERY page (v0.1.77), in the
        // same order as EXTRA_ENHANCED_SOURCE_PATHS, which
        // holds the source (raw) path each one came from. The
        // caller matches by source path, so a page is never
        // put in the wrong slot.
        const val EXTRA_ENHANCED_PATHS = "enhanced_paths"
        const val EXTRA_ENHANCED_SOURCE_PATHS = "enhanced_source_paths"
        // The document name the caller already has (S-M4):
        // Enhance used to invent a fresh "Femilaa <date>"
        // on every entry, so a name typed in an earlier run
        // was lost on re-entry and the caller's name was
        // overwritten on save.
        const val EXTRA_DOC_NAME = "doc_name"

        // Rotation state keys (H17): the session saved in
        // onSaveInstanceState so a rotation loses nothing.
        private const val KEY_PAGES = "pages"
        private const val KEY_PAGE_PATHS = "page_paths"
        private const val KEY_PAGE_INDEX = "page_index"
        private const val KEY_FILTER_PATHS = "filter_paths"
        private const val KEY_FILTER_NAMES = "filter_names"
        private const val KEY_ADJ_PATHS = "adj_paths"
        private const val KEY_ADJ_BRIGHTNESS = "adj_brightness"
        private const val KEY_ADJ_CONTRAST = "adj_contrast"
        private const val KEY_ADJ_SHARPNESS = "adj_sharpness"
        private const val KEY_RECROP_NEW = "recrop_new"
        private const val KEY_RECROP_OLD = "recrop_old"
        private const val KEY_DRAW_LOCKED = "draw_locked"
        private const val KEY_DRAW_COLOR = "draw_color"
        private const val KEY_DRAW_SIZE = "draw_size"
        // S-M4: the typed document name, so a rotation /
        // re-entry keeps it instead of inventing a fresh one.
        private const val KEY_DOC_NAME = "doc_name"
    }

    private var bitmap: Bitmap? = null
    private var previewBitmap: Bitmap? = null
    private var imagePath: String? = null
    private var selectedFilter = ImageEnhancer.Filter.NO_SHADOW
    private var currentPreview: Bitmap? = null
    // A tap on a filter starts a background preview pass; a
    // fast second tap must not be overwritten by the first
    // pass finishing late — only the latest pass may show.
    private var previewGeneration = 0
    // S-M5: the same guard for the filter-strip thumbnails
    // — a strip built for the old page must never overwrite
    // the new page's strip after a fast swipe.
    private var thumbGeneration = 0
    // S-M9: true while a page load is decoding off-thread.
    // A rotate must not start on a stale bitmap while the
    // new page is still loading (it would write the old
    // page's pixels into the new page's file).
    private var loadInFlight = false
    private var pagePaths: List<String> = emptyList()

    // Batch pages, swipable (v0.1.58, CamScanner-style): every
    // captured page, in order — the current page first, then
    // the rest. A batch shows "2 / 4" in the top bar and the
    // user swipes the page left / right to move between pages
    // and apply a filter to each. A single page has just one
    // entry, so there is nothing to swipe.
    private var allPages: List<String> = emptyList()
    private var currentPageIndex = 0
    // Each page keeps its own filter (default NO_SHADOW), so a
    // filter picked on one page does not change the others.
    // "Apply to all pages", when ticked, overrides this on
    // save and puts the current page's filter on every page.
    private val pageFilters = mutableMapOf<String, ImageEnhancer.Filter>()

    // Draw + Sign + Text (v0.1.82/83) — each page keeps its
    // own drawing and its own placed signature / text, in
    // normalized coordinates (0..1 relative to the page), so
    // they map to any size.
    private val pageDrawings = mutableMapOf<String, MutableList<DrawView.Stroke>>()

    /** A placed overlay (signature or text): its bitmap +
     *  its normalized rect [left, top, right, bottom] on the
     *  page. */
    private data class PlacedOverlay(
        // var: a page rotate turns the overlay bitmap with
        // the page (v0.1.364 M7 consistency).
        var bitmap: Bitmap,
        var rectNorm: FloatArray,
        // Locked (v0.1.96): true once the user taps Done for
        // this overlay — it is FIXED and no longer drags.
        // A fresh overlay starts unlocked so it can be
        // placed; Done locks it. Erase still removes a
        // locked overlay (delete, not move).
        var locked: Boolean = false
    )

    private val pageSignatures = mutableMapOf<String, MutableList<PlacedOverlay>>()
    /** The ImageViews showing this page's signatures in
     *  pageFrame (v0.1.92) — one per signature, rebuilt by
     *  layoutSignatureOverlay(). */
    private val signatureViews = mutableListOf<ImageView>()
    /** Texts per page (v0.1.107): a page can hold MORE
     *  than one text now — adding a second text no longer
     *  deletes the first (the old single-slot map recycled
     *  it). Same shape as signatures since v0.1.92. */
    private val pageTexts = mutableMapOf<String, MutableList<PlacedOverlay>>()
    /** The ImageViews showing this page's NON-selected texts
     *  in pageFrame — one per text, rebuilt by
     *  layoutTextOverlay(). The SELECTED text lives in the
     *  static textBoxContainer (ivTextOverlay) instead, with
     *  the box + X + handle. */
    private val textViews = mutableListOf<ImageView>()
    /** The text currently being edited (v0.1.107) — the one
     *  in the box. Null = none selected; every text shows
     *  plain. */
    private var selectedText: PlacedOverlay? = null

    // The placed text's selection state (v0.1.86): the box,
    // the X and the resize handle are EDITING tools — they
    // show only while the text is selected (just placed, or
    // tapped again). After Done, they go away and only the
    // plain text stays on the page, the way professional
    // apps do it.
    private var textSelected = false

    // Draw / Erase mode state (v0.1.83).
    private enum class ToolMode { NONE, DRAW, ERASE }

    private var toolMode = ToolMode.NONE
    private val drawColors = listOf(
        Color.BLACK, Color.parseColor("#D32F2F"), Color.parseColor("#1976D2"),
        Color.parseColor("#388E3C"), Color.parseColor("#03A9F4")
    )
    private var drawColorIndex = 0
    // Pen sizes in dp: thin / medium / thick.
    private val drawSizesDp = listOf(5f, 9f, 15f)
    private var drawSizeIndex = 1
    private val drawDotViews = mutableListOf<ImageView>()
    private val drawDotDrawables = mutableListOf<GradientDrawable>()

    // Overlay drag state (view pixels, within pageFrame).
    private var overlayDragOffsetX = 0f
    private var overlayDragOffsetY = 0f
    private var overlayDragging = false

    // Re-crop the current page from the Filter section
    // (v0.1.58): the Crop screen returns the cropped file,
    // which replaces this page here and in the batch list.
    private val cropLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val croppedPath =
                    result.data?.getStringExtra(CropActivity.EXTRA_CROPPED_PATH)
                if (croppedPath != null) {
                    val file = File(croppedPath)
                    if (file.exists()) {
                        // Capture the on-screen drawing first —
                        // it is only stored on swipe / save /
                        // tool-exit, so live strokes would
                        // otherwise stay keyed to the old path.
                        storeCurrentOverlays()
                        val oldPath = imagePath
                        imagePath = croppedPath
                        if (oldPath != null) {
                            allPages = allPages.map { if (it == oldPath) croppedPath else it }
                            pagePaths = pagePaths.map { if (it == oldPath) croppedPath else it }
                            pageFilters.remove(oldPath)
                            // H16: a re-crop must not silently
                            // discard the page's work — migrate
                            // the drawing, signatures, texts,
                            // per-page adjustments (M-S2) and
                            // the draw lock (L-S2) from the old
                            // path to the new cropped path, and
                            // move the shared-store entry too.
                            pageDrawings.remove(oldPath)?.let { pageDrawings[croppedPath] = it }
                            pageSignatures.remove(oldPath)?.let { pageSignatures[croppedPath] = it }
                            pageTexts.remove(oldPath)?.let { pageTexts[croppedPath] = it }
                            pageBrightness.remove(oldPath)?.let { pageBrightness[croppedPath] = it }
                            pageContrast.remove(oldPath)?.let { pageContrast[croppedPath] = it }
                            pageSharpness.remove(oldPath)?.let { pageSharpness[croppedPath] = it }
                            if (pageDrawLocked.remove(oldPath)) pageDrawLocked.add(croppedPath)
                            OverlayStore.get(oldPath)?.let {
                                OverlayStore.put(croppedPath, it)
                                OverlayStore.remove(oldPath)
                            }
                            // H16: the caller matches a returned
                            // page by its SOURCE (raw) path, so
                            // remember the original path the
                            // cropped file came from — the save
                            // result reports that as the source,
                            // and the enhanced file itself is
                            // built from the new cropped file.
                            // (A second re-crop chains through
                            // the first one's source.)
                            recropSources[croppedPath] =
                                recropSources.remove(oldPath) ?: oldPath
                        }
                        pageFilters[croppedPath] = selectedFilter
                        loadPageBitmap(croppedPath)
                    }
                }
            }
        }

    // Two Enhance modes (v0.1.96): true when opened from the
    // Batch thumbnail (review — back-arrow shows, Adjust
    // lives on the selected filter), false from the Export
    // button (back-arrow hidden, Adjust in the bar).
    private var fromThumbnail = false

    // Manual adjustments (the Adjust panel), on top of the
    // filter — PER PAGE (M-S2), parallel to pageFilters, so
    // each page keeps its own Brightness / Contrast /
    // Sharpness instead of one global set applied to every
    // page on save. Sharpness starts at 40, not 0 (v0.1.58
    // set 20, raised to 40 in v0.1.59): the user asked for a
    // little more sharpness by default, everywhere, so text
    // is always clearly visible — and 20 was too subtle to
    // see, so it did not look like it worked at all. 40 is
    // the level the user themself set by hand (39) — clearly
    // crisp, without halos. Every filter gets this sharpen
    // boost unless the user moves the slider.
    private val pageBrightness = mutableMapOf<String, Float>()
    private val pageContrast = mutableMapOf<String, Float>()
    private val pageSharpness = mutableMapOf<String, Float>()

    /** This page's Brightness / Contrast / Sharpness (M-S2),
     *  defaulting to 0 / 1 / 40 for a page never adjusted. */
    private fun adjustmentsFor(path: String?): Triple<Float, Float, Float> =
        Triple(
            pageBrightness[path] ?: 0f,
            pageContrast[path] ?: 1f,
            pageSharpness[path] ?: 40f
        )

    /** Store the current page's Brightness / Contrast /
     *  Sharpness (M-S2). */
    private fun setCurrentAdjustments(b: Float, c: Float, s: Float) {
        val path = imagePath ?: return
        pageBrightness[path] = b
        pageContrast[path] = c
        pageSharpness[path] = s
    }

    // Save race guard (M-S1): save() runs on a raw thread —
    // a second tick, a Back press or a navigation mid-save
    // must not start a second save or finish the screen
    // under the thread. The thread itself is kept so
    // onDestroy can tell whether it is still running.
    @Volatile
    private var isSaving = false
    private var saveThread: Thread? = null
    // Rotate race guard (M-S1): rotateLeft() reads `bitmap`
    // on a background thread while loadPageBitmap() can
    // recycle it — the load must not recycle it mid-rotate.
    @Volatile
    private var rotateInFlight = false
    // Compare hold (L-S2): true while the Compare button is
    // held down (the original image is showing).
    private var comparing = false
    // Re-crop source map (H16): cropped path -> the original
    // raw path the caller knows, so the save result's source
    // list still matches the caller's page.
    private val recropSources = mutableMapOf<String, String>()
    // Draw lock (L-S2): pages whose drawing was finished
    // with Done — re-entering Draw / Erase cannot add or
    // erase strokes on them, like Sign / Text lock their
    // overlays on Done.
    private val pageDrawLocked = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_enhance)
        // v0.1.364 (M6): restore persisted overlays with
        // the draft after process death.
        OverlayStore.attach(filesDir)

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, false)
        // M-S1: Back during a save must wait — finishing the
        // screen under the save thread corrupts the save.
        // The top-bar back button and the back-to-capture
        // button are guarded the same way.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!finishIfNotSaving()) {
                    Toast.makeText(
                        this@EnhanceActivity, "Saving — please wait", Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            if (!finishIfNotSaving()) {
                Toast.makeText(this, "Saving — please wait", Toast.LENGTH_SHORT).show()
            }
        }

        // Default document name, CamScanner style: "Femilaa 11-12-2026 19.53".
        // S-M4: keep a name that already exists — a name
        // restored after a rotation, or the caller's name
        // passed in — instead of inventing a fresh one on
        // every entry (which lost a typed name on re-entry
        // and overwrote the caller's name on save).
        val name = savedInstanceState?.getString(KEY_DOC_NAME)
            ?: intent.getStringExtra(EXTRA_DOC_NAME)
            ?: "Femilaa " + SimpleDateFormat("dd-MM-yyyy HH.mm", Locale.getDefault()).format(Date())
        findViewById<EditText>(R.id.etDocName).setText(name)

        pagePaths = intent.getStringArrayListExtra(EXTRA_PAGE_PATHS) ?: emptyList()
        imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
        // Two Enhance modes (v0.1.96): thumbnail mode shows
        // the left back-arrow (go back to the camera and
        // capture more) and hides Adjust from the bar (it
        // lives on the selected filter); Export mode hides
        // the back-arrow and shows Adjust in the bar.
        fromThumbnail = intent.getBooleanExtra(EXTRA_FROM_THUMBNAIL, false)
        findViewById<ImageButton>(R.id.btnBackToCapture).visibility =
            if (fromThumbnail) View.VISIBLE else View.GONE
        findViewById<LinearLayout>(R.id.btnAdjust).visibility =
            if (fromThumbnail) View.GONE else View.VISIBLE
        findViewById<ImageButton>(R.id.btnBackToCapture).setOnClickListener {
            if (!finishIfNotSaving()) {
                Toast.makeText(this, "Saving — please wait", Toast.LENGTH_SHORT).show()
            }
        }
        // Compare (L-S2, v0.1.263): Split Square icon, 20dp —
        // press-and-hold shows the ORIGINAL (unfiltered) page;
        // release restores the filtered preview. Standard
        // photo-editor Compare. Icon tints Sky Blue while held.
        val btnCompare = findViewById<ImageView>(R.id.btnCompare)
        btnCompare.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    comparing = true
                    previewBitmap?.let {
                        findViewById<ImageView>(R.id.ivPage).setImageBitmap(it)
                    }
                    btnCompare.setColorFilter(getColor(R.color.scanner_sky_blue))
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    comparing = false
                    currentPreview?.let {
                        findViewById<ImageView>(R.id.ivPage).setImageBitmap(it)
                    } ?: previewBitmap?.let {
                        findViewById<ImageView>(R.id.ivPage).setImageBitmap(it)
                    }
                    btnCompare.setColorFilter(Color.parseColor("#B0B0B0"))
                    true
                }
                else -> false
            }
        }
        // Every page, in order, without duplicates — the
        // current page first. (pagePaths may or may not
        // already contain it, depending on the caller.)
        val first = imagePath
        allPages = if (first == null) {
            pagePaths
        } else {
            listOf(first) + pagePaths.filter { it != first }
        }
        currentPageIndex = 0
        // H17: rotation — restore the pre-rotation session
        // instead of rebuilding from the intent (which loses
        // re-crops, the current page, filters and
        // adjustments). The overlays themselves were written
        // to the store in onSaveInstanceState and load back
        // in loadOverlaysFromStore() below.
        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList(KEY_PAGES)?.let { restored ->
                if (restored.isNotEmpty()) allPages = restored
            }
            savedInstanceState.getStringArrayList(KEY_PAGE_PATHS)?.let { restored ->
                if (restored.isNotEmpty()) pagePaths = restored
            }
            currentPageIndex = savedInstanceState.getInt(KEY_PAGE_INDEX, 0)
                .coerceIn(0, (allPages.size - 1).coerceAtLeast(0))
            imagePath = allPages.getOrNull(currentPageIndex) ?: imagePath
            restoreSavedState(savedInstanceState)
        }
        if (allPages.size > 1) {
            findViewById<View>(R.id.applyAllRow).visibility = View.VISIBLE
            findViewById<TextView>(R.id.tvApplyAllCount).text =
                "(${allPages.size} pages)"
            // The batch end step starts with "Apply to all
            // pages" already ticked — one filter choice covers
            // the whole batch.
            if (intent.getBooleanExtra(EXTRA_APPLY_ALL_CHECKED, false)) {
                findViewById<CheckBox>(R.id.cbApplyAll).isChecked = true
            }
            updatePageIndicator()
        }
        // v0.1.146 (Batch 30): the tick MUST show — v0.1.145's
        // android:buttonTint="@null" did NOT clear the
        // Material3 theme's primary-blue tint on the phone
        // (the box stayed solid blue, tick invisible), because
        // AppCompat reads the tint from its own app:buttonTint
        // / theme default, not android:buttonTint. Clearing
        // the tint list in code (and re-setting the drawable
        // fresh) is the framework API and is final — no theme
        // default can re-apply after inflation. Tick rendering
        // only; size, position, label and the 1/2 bottom
        // position are untouched.
        findViewById<CheckBox>(R.id.cbApplyAll).apply {
            buttonTintList = null
            buttonDrawable = getDrawable(R.drawable.checkbox_apply_all)
        }
        // Ticking "Apply to all pages" applies the current
        // filter to every page right away (v0.1.70), so the
        // preview shows it on every page — swiping to any page
        // shows this filter. Unticking leaves each page's own
        // filter as it was.
        findViewById<CheckBox>(R.id.cbApplyAll).setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                for (path in allPages) pageFilters[path] = selectedFilter
            }
        }

        val path = imagePath
        if (path == null) {
            Toast.makeText(this, "Image not found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        // Load the overlays made in an earlier Enhance run
        // (v0.1.84) — the drawing, signature and text from a
        // thumbnail review come back here, so they are still
        // on the page and are not lost when this run saves.
        loadOverlaysFromStore()
        loadPageBitmap(path)
        setupSwipe()

        findViewById<LinearLayout>(R.id.btnRotate).setOnClickListener { rotateLeft() }
        val btnSave = findViewById<ImageButton>(R.id.btnSave)
        btnSave.setOnClickListener { save() }
        // Symbol only, no text (user pick): the icon says what
        // happens next. "Continue" from a thumbnail review
        // (back to the camera) shows a right arrow; "Finish"
        // from Done / Single / Book (on to Preview / Export)
        // shows a tick.
        btnSave.setImageResource(
            if (intent.getStringExtra(EXTRA_CONFIRM_LABEL) == "Continue")
                R.drawable.ic_arrow_right else R.drawable.ic_check
        )
        // Adjust opens ONLY from its menu button — never on its
        // own after a capture. The panel stays hidden until the
        // user asks for it.
        findViewById<LinearLayout>(R.id.btnAdjust).setOnClickListener { toggleAdjustPanel() }
        findViewById<TextView>(R.id.btnAdjustReset).setOnClickListener { resetAdjustments() }
        findViewById<TextView>(R.id.btnAdjustClose).setOnClickListener {
            setAdjustPanelVisible(false)
        }
        // Crop — re-crop the current page from the Filter
        // section, right next to Adjust.
        findViewById<LinearLayout>(R.id.btnCrop).setOnClickListener { openCrop() }
        // Draw — freehand markup (v0.1.82). Erase — rub out
        // strokes (v0.1.83). Text — type text and place it
        // (v0.1.83).
        findViewById<LinearLayout>(R.id.btnDraw).setOnClickListener { setToolMode(ToolMode.DRAW) }
        findViewById<LinearLayout>(R.id.btnErase).setOnClickListener { setToolMode(ToolMode.ERASE) }
        findViewById<LinearLayout>(R.id.btnText).setOnClickListener { openAddTextDialog() }
        setupDrawPanel()
        // Sign — signature pad + placement (v0.1.82).
        findViewById<LinearLayout>(R.id.btnSign).setOnClickListener { openSignaturePad() }
        findViewById<TextView>(R.id.btnSignRemove).setOnClickListener { removeSignature() }
        findViewById<TextView>(R.id.btnSignDone).setOnClickListener {
            // Done — the signatures are FIXED now (v0.1.96):
            // lock every signature on this page so none of
            // them drags any more.
            pageSignatures[imagePath]?.forEach { it.locked = true }
            findViewById<View>(R.id.signPanel).visibility = View.GONE
        }
        // (v0.1.92) Signature dragging is attached per-view
        // in layoutSignatureOverlay() — there is no single
        // static signature view any more.
        // Text — the placed text's panel (v0.1.83) + the
        // Word-style box (v0.1.85): the X on the box deletes
        // it, the corner handle resizes it.
        findViewById<TextView>(R.id.btnTextRemove).setOnClickListener { removeText() }
        findViewById<TextView>(R.id.btnTextDone).setOnClickListener {
            // Done — the text is FIXED now (v0.1.96): lock it
            // so it no longer drags or re-selects. Deselect
            // it: the box, the X and the handle go away, and
            // only the plain text stays on the page (v0.1.86).
            pageTexts[imagePath]?.forEach { it.locked = true }
            selectedText = null
            textSelected = false
            layoutTextOverlay()
            findViewById<View>(R.id.textPanel).visibility = View.GONE
        }
        findViewById<View>(R.id.btnTextDelete).setOnClickListener { removeText() }
        setupTextDrag()
        setupTextResize()
        setupAdjustSliders()
    }

    /** M-S1: finish only when no save is running — true
     *  when the screen was finished, false while saving. */
    private fun finishIfNotSaving(): Boolean {
        if (isSaving) return false
        // S-M6: keep in-progress drawing strokes — Back used
        // to finish without storing them, so strokes made
        // since the last tool-mode exit / swipe / rotate /
        // save were lost. storeCurrentOverlays() replaces
        // the page's slot (it never appends), so calling it
        // here cannot duplicate strokes on return, and the
        // normal save path (which stores first, too) is
        // unchanged. Skipped mid-load: while a page is still
        // loading the DrawView still holds the previous
        // page's strokes (or none), and storing those under
        // the new page's path would corrupt it — the previous
        // page's strokes were already stored before the
        // swipe, so nothing is lost by skipping.
        if (!loadInFlight) storeCurrentOverlays()
        finish()
        return true
    }

    /** H17: rotation must not lose the session. The
     *  in-progress overlays are written to the store first
     *  (the store survives recreation — the bitmaps are
     *  re-decoded from its PNG files on restore), then the
     *  lightweight state goes in the bundle. */
    override fun onSaveInstanceState(outState: Bundle) {
        storeCurrentOverlays()
        writeAllOverlaysToStore()
        outState.putStringArrayList(KEY_PAGES, ArrayList(allPages))
        outState.putStringArrayList(KEY_PAGE_PATHS, ArrayList(pagePaths))
        outState.putInt(KEY_PAGE_INDEX, currentPageIndex)
        val filterPaths = ArrayList<String>()
        val filterNames = ArrayList<String>()
        for ((path, filter) in pageFilters) {
            filterPaths.add(path)
            filterNames.add(filter.name)
        }
        outState.putStringArrayList(KEY_FILTER_PATHS, filterPaths)
        outState.putStringArrayList(KEY_FILTER_NAMES, filterNames)
        // Per-page adjustments (M-S2), parallel to
        // KEY_ADJ_PATHS.
        val adjPaths = ArrayList<String>()
        val adjBrightness = FloatArray(allPages.size)
        val adjContrast = FloatArray(allPages.size)
        val adjSharpness = FloatArray(allPages.size)
        for ((i, path) in allPages.withIndex()) {
            adjPaths.add(path)
            val (b, c, s) = adjustmentsFor(path)
            adjBrightness[i] = b
            adjContrast[i] = c
            adjSharpness[i] = s
        }
        outState.putStringArrayList(KEY_ADJ_PATHS, adjPaths)
        outState.putFloatArray(KEY_ADJ_BRIGHTNESS, adjBrightness)
        outState.putFloatArray(KEY_ADJ_CONTRAST, adjContrast)
        outState.putFloatArray(KEY_ADJ_SHARPNESS, adjSharpness)
        val recropNew = ArrayList<String>()
        val recropOld = ArrayList<String>()
        for ((newPath, oldPath) in recropSources) {
            recropNew.add(newPath)
            recropOld.add(oldPath)
        }
        outState.putStringArrayList(KEY_RECROP_NEW, recropNew)
        outState.putStringArrayList(KEY_RECROP_OLD, recropOld)
        outState.putStringArrayList(KEY_DRAW_LOCKED, ArrayList(pageDrawLocked))
        outState.putInt(KEY_DRAW_COLOR, drawColorIndex)
        outState.putInt(KEY_DRAW_SIZE, drawSizeIndex)
        // S-M4: the typed document name (see onCreate).
        outState.putString(
            KEY_DOC_NAME,
            findViewById<EditText>(R.id.etDocName).text.toString()
        )
        super.onSaveInstanceState(outState)
    }

    /** H17: restore the maps saved in onSaveInstanceState
     *  (the page list + index are restored in onCreate). */
    private fun restoreSavedState(saved: Bundle) {
        val filterPaths = saved.getStringArrayList(KEY_FILTER_PATHS)
        val filterNames = saved.getStringArrayList(KEY_FILTER_NAMES)
        if (filterPaths != null && filterNames != null) {
            for (i in filterPaths.indices) {
                val name = filterNames.getOrNull(i) ?: continue
                try {
                    pageFilters[filterPaths[i]] = ImageEnhancer.Filter.valueOf(name)
                } catch (_: IllegalArgumentException) {
                }
            }
        }
        val adjPaths = saved.getStringArrayList(KEY_ADJ_PATHS)
        val adjB = saved.getFloatArray(KEY_ADJ_BRIGHTNESS)
        val adjC = saved.getFloatArray(KEY_ADJ_CONTRAST)
        val adjS = saved.getFloatArray(KEY_ADJ_SHARPNESS)
        if (adjPaths != null && adjB != null && adjC != null && adjS != null) {
            for (i in adjPaths.indices) {
                pageBrightness[adjPaths[i]] = adjB.getOrNull(i) ?: 0f
                pageContrast[adjPaths[i]] = adjC.getOrNull(i) ?: 1f
                pageSharpness[adjPaths[i]] = adjS.getOrNull(i) ?: 40f
            }
        }
        val recropNew = saved.getStringArrayList(KEY_RECROP_NEW)
        val recropOld = saved.getStringArrayList(KEY_RECROP_OLD)
        if (recropNew != null && recropOld != null) {
            for (i in recropNew.indices) {
                recropSources[recropNew[i]] = recropOld.getOrNull(i) ?: continue
            }
        }
        saved.getStringArrayList(KEY_DRAW_LOCKED)?.let { pageDrawLocked.addAll(it) }
        drawColorIndex = saved.getInt(KEY_DRAW_COLOR, drawColorIndex)
        drawSizeIndex = saved.getInt(KEY_DRAW_SIZE, drawSizeIndex)
    }

    /** Decode [path] sampled down so its longest side is at
     *  most [maxSide] px (S-H5). A Full Sensor capture is
     *  ~4000 px — decoding it whole, then downsampling a
     *  COPY for the preview, held 2–3 full-res bitmaps at
     *  once and could OOM, losing the Enhance session. The
     *  sampled decode allocates only the sampled bitmap.
     *  Full-res is decoded only where a file is written back
     *  (save()'s per-page step, rotateLeft()) — never here,
     *  the preview path. Null when the file cannot be read. */
    private fun decodeSampled(path: String, maxSide: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            val max = maxOf(bounds.outWidth, bounds.outHeight)
            while (max / sample > maxSide) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(path, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /** Load one page (by path) into the preview: decode it,
     *  restore that page's own filter, show the raw page at
     *  once, then swap in the filtered version when ready.
     *  Used for the first page, for a swipe to another page,
     *  and after a re-crop. */
    private fun loadPageBitmap(path: String, onReady: (() -> Unit)? = null) {
        loadInFlight = true
        Thread {
            try {
                // S-H5: sampled to 2048 px, not full-res —
                // the preview needs 1200 and the strip 160,
                // and the strokes / signatures / texts are all
                // normalized, so nothing here needs full-res.
                // save() decodes each page full-res from its
                // file instead of using this bitmap.
                val bmp = decodeSampled(path, 2048)
                // Downsample off the UI thread (v0.1.78):
                // scaling a full-res photo on the UI thread
                // stalls it and the screen lags. The preview
                // and the filter thumbnails' source are both
                // made here, so the UI thread only ever
                // receives ready bitmaps.
                val preview = if (bmp != null) downsample(bmp, 1200) else null
                val thumb = if (bmp != null) {
                    Bitmap.createScaledBitmap(
                        bmp, 160, (160f * bmp.height / bmp.width).toInt(), true
                    )
                } else null
                runOnUiThread {
                    loadInFlight = false
                    if (bmp == null || preview == null || thumb == null) {
                        Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                        finish()
                        return@runOnUiThread
                    }
                    // S-M9: a rotate owns this page right now —
                    // do not swap a fresh bitmap under it (its
                    // completion sets the bitmaps itself). The
                    // slide still ends so the screen never
                    // sticks mid-swipe.
                    if (rotateInFlight) {
                        bmp.recycle()
                        preview.recycle()
                        thumb.recycle()
                        onReady?.invoke()
                        return@runOnUiThread
                    }
                    // M-S1: a rotate may still be reading the
                    // old bitmap on its thread — do not
                    // recycle it under the rotate. (The one
                    // skipped bitmap is reclaimed by GC.)
                    if (!rotateInFlight) bitmap?.recycle()
                    previewBitmap?.recycle()
                    currentPreview?.recycle()
                    currentPreview = null
                    bitmap = bmp
                    previewBitmap = preview
                    // A page load ends any Compare hold (L-S2).
                    comparing = false
                    // This page's own filter (default NO_SHADOW).
                    selectedFilter = pageFilters[path] ?: ImageEnhancer.Filter.NO_SHADOW
                    // M-S2: this page's own slider values.
                    syncAdjustSliders()
                    // Show the downsampled preview at once, then
                    // swap in the filtered version when it is
                    // ready. Never put the full-res bitmap on
                    // the screen (v0.1.77) — uploading a huge
                    // texture stalls the UI thread and the
                    // screen lags; the full-res bitmap is only
                    // needed at save time.
                    findViewById<ImageView>(R.id.ivPage).setImageBitmap(previewBitmap)
                    applyFilterToPreview(selectedFilter)
                    buildFilterThumbnails(thumb)
                    updatePageIndicator()
                    // This page's own drawing + signature.
                    refreshOverlays()
                    onReady?.invoke()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    loadInFlight = false
                    Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()
    }

    /** "1 / 2" at the RIGHT end of the "Apply to all pages"
     *  row — only for a batch (v0.1.145, Batch 29: moved
     *  here from the top bar, slightly bigger, so the top
     *  bar is just the document name + Compare). The row
     *  itself is only visible for a batch, so this shows
     *  exactly when the old top indicator did. */
    private fun updatePageIndicator() {
        val indicator = findViewById<TextView>(R.id.tvPageIndicatorBottom)
        if (allPages.size > 1) {
            indicator.visibility = View.VISIBLE
            indicator.text = "${currentPageIndex + 1} / ${allPages.size}"
        } else {
            indicator.visibility = View.GONE
        }
    }

    /** Swipe the page left / right to move between batch
     *  pages (CamScanner-style). A swipe stores the current
     *  page's filter first, so each page keeps the filter
     *  picked for it.
     *
     *  This tracks the drag by hand (ACTION_DOWN → ACTION_UP)
     *  instead of a GestureDetector fling: a fling only fires
     *  for a fast swipe, but the user swipes slowly, like
     *  turning pages in a gallery — a slow drag never fired
     *  onFling, so no page ever came. Any mostly-horizontal
     *  drag past 100px moves a page.
     *
     *  (Zoom was removed in v0.1.85 — the user asked for it
     *  to go from this Filter preview: it felt poor here. The
     *  full-screen page preview still zooms.) */
    private fun setupSwipe() {
        val pageView = findViewById<ImageView>(R.id.ivPage)
        var downX = 0f
        var downY = 0f
        pageView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (allPages.size > 1) {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (abs(dx) > 100f && abs(dx) > abs(dy) * 1.5f) {
                            if (dx < 0) showPage(currentPageIndex + 1)
                            else showPage(currentPageIndex - 1)
                        }
                    }
                    true
                }
                else -> true
            }
        }
    }

    /** Show page [index] (clamped). Only the PAGE slides — a
     *  smooth slide animation on ivPage alone, the way a
     *  gallery does it. The filter strip, the top bar and the
     *  bottom bar never move. (The old code swapped the bitmap
     *  instantly and rebuilt the whole filter row on every
     *  swipe, so the entire screen shook.) A swipe during the
     *  slide is ignored, so two slides never overlap. */
    private var pageAnimating = false

    private fun showPage(index: Int) {
        // M-S1: swiping mid-save would recycle the bitmap
        // the save thread is filtering from — stay put
        // until the save finishes.
        if (isSaving) return
        // S-M9: swiping mid-rotate would leave the rotated
        // file without its rotated overlays (the rotate
        // writes the file first, then rotates the overlay
        // rects only for the page still showing) — stay put
        // until the rotate finishes.
        if (rotateInFlight) return
        if (allPages.isEmpty() || pageAnimating) return
        val next = index.coerceIn(0, allPages.size - 1)
        if (next == currentPageIndex) return
        val pageView = findViewById<ImageView>(R.id.ivPage)
        val width = pageView.width.toFloat()
        // Keep the filter picked for the page being left, and
        // its drawing + signature.
        val current = imagePath
        if (current != null) {
            pageFilters[current] = selectedFilter
            storeCurrentOverlays()
        }
        val direction = if (next > currentPageIndex) -1f else 1f
        currentPageIndex = next
        imagePath = allPages[next]
        if (width <= 0f) {
            // Not laid out yet — just load, no animation.
            imagePath?.let { loadPageBitmap(it) }
            return
        }
        pageAnimating = true
        // Slide the old page out toward the swipe, then slide
        // the new page in from the other side.
        pageView.animate()
            .translationX(direction * width)
            .setDuration(180)
            .withEndAction {
                imagePath?.let { path ->
                    loadPageBitmap(path) {
                        pageView.translationX = -direction * width
                        pageView.animate()
                            .translationX(0f)
                            .setDuration(250)
                            .withEndAction { pageAnimating = false }
                            .start()
                    }
                } ?: run { pageAnimating = false }
            }
            .start()
    }

    /** Re-crop the current page: the Crop screen opens for
     *  this page and returns the cropped file here. */
    private fun openCrop() {
        // M-S1: a re-crop mid-save would swap the page out
        // from under the save thread.
        if (isSaving) {
            Toast.makeText(this, "Saving — please wait", Toast.LENGTH_SHORT).show()
            return
        }
        // S-M9: a re-crop mid-rotate (or mid-swipe-load)
        // would swap the page out from under the rotate
        // thread, which writes the rotated pixels back to
        // the page file it started with.
        if (rotateInFlight || pageAnimating || loadInFlight) {
            Toast.makeText(this, "Please wait", Toast.LENGTH_SHORT).show()
            return
        }
        val path = imagePath ?: return
        val intent = Intent(this, CropActivity::class.java)
        intent.putExtra(CropActivity.EXTRA_PHOTO_PATH, path)
        intent.putStringArrayListExtra(
            EnhanceActivity.EXTRA_PAGE_PATHS,
            ArrayList(allPages)
        )
        intent.putExtra(CropActivity.EXTRA_SKIP_ENHANCE, true)
        // S-M4: the document name travels with the re-crop, so
        // the Enhance screen the crop returns to keeps the
        // name instead of inventing a fresh one.
        intent.putExtra(
            CropActivity.EXTRA_DOC_NAME,
            findViewById<EditText>(R.id.etDocName).text.toString()
        )
        cropLauncher.launch(intent)
    }

    /** A downsampled copy for the live preview — fast enough
     *  that a filter tap or a slider move updates at once. */
    private fun downsample(bitmap: Bitmap, maxSide: Int): Bitmap {
        val max = maxOf(bitmap.width, bitmap.height)
        if (max <= maxSide) return bitmap
        val scale = maxSide.toFloat() / max
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt(),
            (bitmap.height * scale).toInt(),
            true
        )
    }

    /** "Apply to all pages" is ticked (and there is more than one page). */
    private fun isApplyAllChecked(): Boolean =
        allPages.size > 1 &&
            findViewById<CheckBox>(R.id.cbApplyAll)?.isChecked == true

    /** Filter + adjustments, on the preview bitmap. */
    private fun applyFilterToPreview(filter: ImageEnhancer.Filter) {
        val bmp = previewBitmap ?: return
        selectedFilter = filter
        // Remember this filter for the page being shown, so a
        // swipe to another page and back keeps it. When "Apply
        // to all pages" is ticked, remember it for EVERY page
        // (v0.1.70) — otherwise swiping to another page showed
        // that page's old filter and the preview never changed,
        // even though Apply to all was on.
        if (isApplyAllChecked()) {
            for (path in allPages) pageFilters[path] = filter
        } else {
            imagePath?.let { pageFilters[it] = filter }
        }
        // The Adjust panel does NOT open here — a filter tap
        // only changes the filter. The panel opens only from
        // its own menu button.
        val generation = ++previewGeneration
        // M-S2: this page's own adjustments, not the globals.
        val (adjB, adjC, adjS) = adjustmentsFor(imagePath)
        Thread {
            try {
                val filtered = ImageEnhancer.apply(bmp, filter)
                val adjusted = ImageEnhancer.applyAdjustments(
                    filtered, adjB, adjC, adjS
                )
                if (adjusted != filtered) filtered.recycle()
                runOnUiThread {
                    // A newer tap already started its own pass —
                    // this stale result must not overwrite it.
                    if (generation != previewGeneration) {
                        adjusted.recycle()
                        return@runOnUiThread
                    }
                    currentPreview?.recycle()
                    currentPreview = adjusted
                    // L-S2: while Compare is held, keep showing
                    // the original — the filtered preview waits
                    // for the release.
                    if (!comparing) {
                        findViewById<ImageView>(R.id.ivPage).setImageBitmap(adjusted)
                    }
                    updateFilterSelection()
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    /** Show or hide the Adjust panel, and tint its menu
     *  button teal while it is open. */
    private fun setAdjustPanelVisible(visible: Boolean) {
        findViewById<View>(R.id.adjustPanel).visibility =
            if (visible) View.VISIBLE else View.GONE
        val color = if (visible) getColor(R.color.scanner_sky_blue)
            else getColor(android.R.color.white)
        findViewById<ImageView>(R.id.ivAdjustIcon).setColorFilter(color)
        findViewById<TextView>(R.id.tvAdjustLabel).setTextColor(color)
    }

    private fun toggleAdjustPanel() {
        val panel = findViewById<View>(R.id.adjustPanel)
        setAdjustPanelVisible(panel.visibility != View.VISIBLE)
    }

    /** Recompute the preview with the current filter +
     *  adjustments (called when a slider is released). */
    private fun refreshPreview() {
        applyFilterToPreview(selectedFilter)
    }

    private fun setupAdjustSliders() {
        val brightnessSeek = findViewById<SeekBar>(R.id.seekBrightness)
        val contrastSeek = findViewById<SeekBar>(R.id.seekContrast)
        val sharpnessSeek = findViewById<SeekBar>(R.id.seekSharpness)
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                // The value labels update live; the image updates
                // when the finger lifts (a full filter pass on
                // every tick would stutter).
                findViewById<TextView>(R.id.tvBrightnessValue).text =
                    "${brightnessSeek.progress - 100}"
                val contrastValue = 0.5f + contrastSeek.progress / 100f
                findViewById<TextView>(R.id.tvContrastValue).text =
                    String.format(Locale.US, "%.2f", contrastValue)
                findViewById<TextView>(R.id.tvSharpnessValue).text =
                    "${sharpnessSeek.progress}"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                // M-S2: the values belong to THIS page only.
                setCurrentAdjustments(
                    (brightnessSeek.progress - 100).toFloat(),
                    0.5f + contrastSeek.progress / 100f,
                    sharpnessSeek.progress.toFloat()
                )
                refreshPreview()
            }
        }
        brightnessSeek.setOnSeekBarChangeListener(listener)
        contrastSeek.setOnSeekBarChangeListener(listener)
        sharpnessSeek.setOnSeekBarChangeListener(listener)
    }

    /** M-S2: reset THIS page's adjustments to the defaults
     *  (0 / 1.00 / 40) — other pages are untouched. */
    private fun resetAdjustments() {
        setCurrentAdjustments(0f, 1f, 40f)
        syncAdjustSliders()
        refreshPreview()
    }

    /** M-S2: show the current page's own slider values
     *  (each page keeps its own Brightness / Contrast /
     *  Sharpness) — called when a page loads and after a
     *  reset, so swiping to another page shows ITS values. */
    private fun syncAdjustSliders() {
        val (b, c, s) = adjustmentsFor(imagePath)
        findViewById<SeekBar>(R.id.seekBrightness).progress = (b + 100).roundToInt()
        findViewById<SeekBar>(R.id.seekContrast).progress = ((c - 0.5f) * 100).roundToInt()
        findViewById<SeekBar>(R.id.seekSharpness).progress = s.roundToInt()
        findViewById<TextView>(R.id.tvBrightnessValue).text = "${b.toInt()}"
        findViewById<TextView>(R.id.tvContrastValue).text =
            String.format(Locale.US, "%.2f", c)
        findViewById<TextView>(R.id.tvSharpnessValue).text = "${s.toInt()}"
    }

    /** The filter strip's thumbnails, from a 160px source
     *  made off the UI thread (v0.1.78 — scaling the
     *  full-res page on the UI thread stalled it). The
     *  source thumb is this call's own, so it is recycled
     *  when the strip is done with it. */
    private fun buildFilterThumbnails(thumb: Bitmap) {
        val filters = ImageEnhancer.Filter.values()
        val row = findViewById<LinearLayout>(R.id.filterRow)
        // The thumbnail items are built ONCE. On a page switch
        // the row already has its items — only the thumbnail
        // images change, in place, so the strip never moves or
        // flickers. (The old code removed every view and
        // rebuilt the row on every swipe, which made the whole
        // filter strip shake together with the page.)
        val firstBuild = row.childCount != filters.size
        if (firstBuild) row.removeAllViews()
        // S-M5: generation guard (like previewGeneration) —
        // a strip built for the page the user just swiped
        // away from must never overwrite the new page's
        // strip. Stale results recycle their bitmap and stop.
        val generation = ++thumbGeneration
        Thread {
            try {
                for ((index, filter) in filters.withIndex()) {
                    if (generation != thumbGeneration) break
                    try {
                        val filtered = ImageEnhancer.apply(thumb, filter)
                        runOnUiThread {
                            if (generation != thumbGeneration) {
                                filtered.recycle()
                                return@runOnUiThread
                            }
                            // L-1: decide add-vs-update HERE, by
                            // the row's state at this moment —
                            // not from the `firstBuild` captured
                            // when this build started. Two
                            // concurrent builds could both
                            // capture firstBuild=true and both
                            // inflate+add the same slot. A slot
                            // that already exists is updated in
                            // place; a new item is added only
                            // into the next empty slot (index ==
                            // childCount), so the strip can never
                            // hold the same filter twice. A gap
                            // (index > childCount) cannot happen
                            // for the current generation — its
                            // posts run in order — and is dropped
                            // rather than added out of place.
                            if (index < row.childCount) {
                                // Update the existing thumbnail in place.
                                // S-M5: recycle the bitmap being
                                // replaced instead of leaking one
                                // 160px bitmap per swipe.
                                val image = row.getChildAt(index)
                                    .findViewById<ImageView>(R.id.ivFilterThumb)
                                val old = (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                                if (old != null && old != filtered && !old.isRecycled) old.recycle()
                                image.setImageBitmap(filtered)
                            } else if (index == row.childCount) {
                                val item = layoutInflater.inflate(R.layout.item_filter, row, false)
                                val image = item.findViewById<ImageView>(R.id.ivFilterThumb)
                                val label = item.findViewById<TextView>(R.id.tvFilterLabel)
                                image.setImageBitmap(filtered)
                                label.text = filter.label
                                item.tag = filter
                                item.setOnClickListener {
                                    applyFilterToPreview(filter)
                                }
                                // The tune icon on this thumbnail
                                // (v0.1.96, thumbnail mode only):
                                // tapping it opens the Adjust panel.
                                item.findViewById<ImageView>(R.id.ivFilterAdjust)
                                    .setOnClickListener { toggleAdjustPanel() }
                                row.addView(item)
                            } else {
                                filtered.recycle()
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                thumb.recycle()
            }
            runOnUiThread {
                if (generation == thumbGeneration) updateFilterSelection()
            }
        }.start()
    }

    private fun updateFilterSelection() {
        val row = findViewById<LinearLayout>(R.id.filterRow)
        for (i in 0 until row.childCount) {
            val item = row.getChildAt(i)
            val filter = item.tag as? ImageEnhancer.Filter ?: continue
            val selected = filter == selectedFilter
            // Filter names sit on a near-opaque dark strip over
            // the thumbnail (item_filter.xml): white reads clearly
            // on every filter, bright sky + bold marks the selected
            // one. (Dark grey / sky on 50% black was barely visible
            // over light document pages.)
            item.findViewById<TextView>(R.id.tvFilterLabel).apply {
                setTextColor(
                    if (selected) Color.parseColor("#4FC3F7") else Color.WHITE
                )
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
            item.findViewById<ImageView>(R.id.ivFilterThumb).alpha = if (selected) 1f else 0.6f
            item.findViewById<View>(R.id.filterBorder).visibility =
                if (selected) View.VISIBLE else View.INVISIBLE
            // The tune icon lives ONLY on the selected filter
            // AND only in thumbnail mode (v0.1.96) — in Export
            // mode Adjust is in the bottom bar, so no icon.
            item.findViewById<View>(R.id.ivFilterAdjust).visibility =
                if (fromThumbnail && selected) View.VISIBLE else View.GONE
        }
    }

    private fun rotateLeft() {
        val path = imagePath ?: return
        // M-S1: no rotate while a save is running (the save
        // thread is reading this bitmap), and no second
        // rotate on top of one already running.
        if (isSaving || rotateInFlight) {
            if (isSaving) {
                Toast.makeText(this, "Saving — please wait", Toast.LENGTH_SHORT).show()
            }
            return
        }
        // S-M9: no rotate while a page is still sliding in
        // or loading — the in-memory bitmap still belongs to
        // the OLD page, and rotating it would write the old
        // page's pixels into the new page's file.
        if (pageAnimating || loadInFlight) {
            Toast.makeText(this, "Loading — please wait", Toast.LENGTH_SHORT).show()
            return
        }
        // Rotate + downsample off the UI thread (v0.1.78):
        // both touch every pixel of the full-res page and
        // stall the screen when done on the UI thread. The
        // result is applied only if this is still the page
        // being shown (the user may have swiped meanwhile —
        // showPage is blocked during a rotate, so that
        // should not happen; the check below still guards it).
        rotateInFlight = true
        Thread {
            var rotated: Bitmap? = null
            var preview: Bitmap? = null
            var display: Bitmap? = null
            try {
                // S-H5: the preview bitmap is sampled (2048),
                // so it cannot be the rotate source — decode
                // the page file full-res here, one bitmap at a
                // time, for the write-back. The rotation is
                // persisted to the file, so save() can decode
                // the rotated page from its file later.
                val src = BitmapFactory.decodeFile(path)
                if (src == null) {
                    runOnUiThread {
                        rotateInFlight = false
                        Toast.makeText(this, "Couldn't rotate", Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }
                val matrix = Matrix()
                matrix.postRotate(-90f)
                rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
                src.recycle()
                preview = downsample(rotated, 1200)
                display = downsample(rotated, 2048)
                // Persist the rotation (v0.1.88): write the
                // rotated bitmap back to this page's file, so
                // the rotation is not lost when the user
                // presses tick, goes out and comes back — the
                // next Enhance run loads this (rotated) file,
                // not the old unrotated one. The filter is
                // still applied once from this file, so nothing
                // is double-filtered.
                // S-M14 + write-back safety: go through a temp
                // file and rename — a failed compress (or a
                // failed rename) must never truncate the
                // original in place, and a failed write is
                // reported instead of silently keeping the
                // unrotated file.
                var persisted = false
                val tmp = File(cacheDir, "rotate_tmp_${System.currentTimeMillis()}.jpg")
                try {
                    var wrote = false
                    tmp.outputStream().use { stream ->
                        wrote = rotated.compress(Bitmap.CompressFormat.JPEG, 95, stream)
                    }
                    if (wrote && tmp.exists() && tmp.length() > 0) {
                        persisted = tmp.renameTo(File(path))
                        if (!persisted) persisted = tmp.renameTo(File(path))
                    }
                    if (!persisted) {
                        try { tmp.delete() } catch (_: Throwable) { }
                    }
                } catch (_: Throwable) {
                    persisted = false
                    try { tmp.delete() } catch (_: Throwable) { }
                }
                runOnUiThread {
                    rotateInFlight = false
                    val rot = rotated
                    val prev = preview
                    val disp = display
                    if (rot == null || prev == null || disp == null) {
                        prev?.recycle()
                        if (disp != null && disp != rot) disp.recycle()
                        rot?.recycle()
                        Toast.makeText(this, "Rotate failed", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    if (!persisted) {
                        prev.recycle()
                        if (disp != rot) disp.recycle()
                        rot.recycle()
                        Toast.makeText(this, "Rotate failed", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    if (imagePath != path) {
                        // The page changed mid-rotate (the
                        // swipe / re-crop guards above should
                        // prevent this): the file IS rotated, so
                        // rotate this page's stored overlay
                        // rects + strokes with it instead of
                        // leaving them misaligned with the
                        // rotated file (S-M9).
                        pageSignatures[path]?.forEach { sig ->
                            sig.rectNorm = DrawView.rotateRectCCW(sig.rectNorm)
                        }
                        pageTexts[path]?.forEach { txt ->
                            txt.rectNorm = DrawView.rotateRectCCW(txt.rectNorm)
                        }
                        rotateStoredStrokesCCW(path, rot.width, rot.height)
                        rotateOverlayBitmapsCCW(path)
                        writeOverlaysToStore(path)
                        prev.recycle()
                        if (disp != rot) disp.recycle()
                        rot.recycle()
                        return@runOnUiThread
                    }
                    val oldW = bitmap?.width ?: rot.width
                    val oldH = bitmap?.height ?: rot.height
                    bitmap?.recycle()
                    previewBitmap?.recycle()
                    bitmap = disp
                    previewBitmap = prev
                    if (rot != disp && rot != prev) rot.recycle()
                    findViewById<ImageView>(R.id.ivPage).setImageBitmap(previewBitmap)
                    // The drawing + signature rotate with the
                    // page (v0.1.82), so they stay where the
                    // user put them.
                    val drawView = findViewById<DrawView>(R.id.drawView)
                    drawView.rotateStrokesCCW(oldW, oldH)
                    drawView.setContentSize(disp.width, disp.height)
                    pageDrawings[path] = drawView.getStrokes().toMutableList()
                    pageSignatures[path]?.forEach { sig ->
                        sig.rectNorm = DrawView.rotateRectCCW(sig.rectNorm)
                    }
                    pageTexts[path]?.forEach { txt ->
                        txt.rectNorm = DrawView.rotateRectCCW(txt.rectNorm)
                    }
                    rotateOverlayBitmapsCCW(path)
                    // Persist the rotated overlays now
                    // (v0.1.88), so they stay aligned with
                    // the rotated file even if the user
                    // leaves without pressing tick.
                    writeOverlaysToStore(path)
                    refreshOverlays()
                    applyFilterToPreview(selectedFilter)
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    rotateInFlight = false
                    preview?.recycle()
                    if (display != null && display != rotated) display.recycle()
                    rotated?.recycle()
                    Toast.makeText(this, "Rotate failed", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** v0.1.364 (M7): rotate [path]'s signature/text
     *  BITMAPS 90° counter-clockwise with the page. Only
     *  their rects used to turn, so a signature was drawn
     *  stretched sideways into the swapped rect. A bitmap
     *  that cannot rotate keeps its old form. */
    private fun rotateOverlayBitmapsCCW(path: String) {
        val overlays = (pageSignatures[path] ?: emptyList()) +
            (pageTexts[path] ?: emptyList())
        for (overlay in overlays) {
            try {
                val matrix = android.graphics.Matrix()
                matrix.postRotate(-90f)
                val rotated = Bitmap.createBitmap(
                    overlay.bitmap, 0, 0,
                    overlay.bitmap.width, overlay.bitmap.height,
                    matrix, true
                )
                val old = overlay.bitmap
                overlay.bitmap = rotated
                if (old !== rotated) {
                    try { old.recycle() } catch (_: Throwable) { }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** S-M9: rotate the STORED strokes of [path] 90 degrees
     *  counter-clockwise (same math as
     *  DrawView.rotateStrokesCCW, which only works on the
     *  strokes the DrawView is showing). Used when a rotate
     *  finishes after the page changed, so the stored
     *  drawing stays aligned with the rotated file.
     *  [newW]/[newH] are the rotated bitmap's dimensions. */
    private fun rotateStoredStrokesCCW(path: String, newW: Int, newH: Int) {
        if (newW <= 0 || newH <= 0) return
        val stored = pageDrawings[path] ?: return
        // CCW: (nx, ny) -> (ny, 1 - nx); the width re-bases
        // from the old width to the new width (newH / newW
        // is the old W / old H for a 90-degree rotation).
        val ratio = newH.toFloat() / newW
        pageDrawings[path] = stored.map { stroke ->
            val pts = stroke.points.map {
                android.graphics.PointF(it.y, 1f - it.x)
            }.toMutableList()
            DrawView.Stroke(pts, stroke.color, stroke.widthNorm * ratio)
        }.toMutableList()
    }

    // ---------- Draw + Sign (v0.1.82) ----------

    private fun dpToPx(dp: Float): Float =
        dp * resources.displayMetrics.density

    /** The page bitmap's displayed rect inside pageFrame
     *  (fitCenter): [left, top, width, height] in view pixels. */
    private fun displayedRect(): FloatArray {
        val frame = findViewById<View>(R.id.pageFrame)
        val bmp = bitmap
        if (bmp == null || frame.width <= 0 || frame.height <= 0) {
            return floatArrayOf(0f, 0f, frame.width.toFloat(), frame.height.toFloat())
        }
        val scale = minOf(
            frame.width.toFloat() / bmp.width,
            frame.height.toFloat() / bmp.height
        )
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        return floatArrayOf((frame.width - dw) / 2f, (frame.height - dh) / 2f, dw, dh)
    }

    /** Load the current page's drawing + signature + text
     *  into the overlays (called after a page loads, a swipe,
     *  or a rotation). */
    private fun refreshOverlays() {
        val bmp = bitmap ?: return
        val path = imagePath
        val drawView = findViewById<DrawView>(R.id.drawView)
        drawView.setContentSize(bmp.width, bmp.height)
        drawView.setStrokes(if (path == null) emptyList() else pageDrawings[path] ?: emptyList())
        // The drawing stays on screen after Done — show the
        // view when this page has one (v0.1.83 fix).
        updateDrawViewVisibility()
        layoutSignatureOverlay()
        // A page that just loaded shows its text plain, with
        // no box — the box comes back only when the text is
        // tapped (v0.1.86).
        textSelected = false
        selectedText = null
        findViewById<View>(R.id.textPanel).visibility = View.GONE
        layoutTextOverlay()
    }

    /** Store the on-screen drawing into this page's slot, so
     *  a swipe or a save keeps it. The signature rect is
     *  already kept live while dragging. Also writes the
     *  page's overlays to the shared store (v0.1.84), so a
     *  later Enhance run finds them. */
    private fun storeCurrentOverlays() {
        val path = imagePath ?: return
        val drawView = findViewById<DrawView>(R.id.drawView)
        pageDrawings[path] = drawView.getStrokes().toMutableList()
        writeOverlaysToStore(path)
    }

    /** Enter / leave a Draw / Erase tool. While drawing or
     *  erasing, the DrawView sits over the page and takes the
     *  touches (so a stroke never becomes a page swipe), and
     *  the draw panel shows. When the tool is left, the
     *  drawing STAYS VISIBLE on the page (v0.1.83 fix — the
     *  DrawView used to hide on Done, so the drawing vanished
     *  from the screen and the user thought it was lost); it
     *  only stops taking touches, so swipes and zooms work
     *  again. */
    private fun setToolMode(mode: ToolMode) {
        // Tapping the active tool again leaves it.
        val leaving = toolMode
        toolMode = if (toolMode == mode) ToolMode.NONE else mode
        val drawView = findViewById<DrawView>(R.id.drawView)
        val panel = findViewById<View>(R.id.drawPanel)
        val colorRow = findViewById<View>(R.id.colorRow)
        if (toolMode == ToolMode.DRAW || toolMode == ToolMode.ERASE) {
            // L-S2: a drawing finished with Done is LOCKED —
            // it can no longer be added to or erased, like
            // Sign / Text lock their overlays on Done.
            val path = imagePath
            if (path != null && pageDrawLocked.contains(path)) {
                toolMode = ToolMode.NONE
                Toast.makeText(
                    this, "Drawing is locked — finished with Done", Toast.LENGTH_SHORT
                ).show()
                return
            }
            // Close the Adjust panel first — the two panels
            // never show together.
            setAdjustPanelVisible(false)
            val bmp = bitmap
            if (bmp != null) drawView.setContentSize(bmp.width, bmp.height)
            drawView.drawEnabled = true
            drawView.eraseMode = (toolMode == ToolMode.ERASE)
            if (toolMode == ToolMode.DRAW) {
                drawView.drawColor = drawColors[drawColorIndex]
                drawView.strokeWidthPx = dpToPx(drawSizesDp[drawSizeIndex])
                colorRow.visibility = View.VISIBLE
            } else {
                // Eraser: a wide rub, no colour.
                drawView.eraseRadiusPx = dpToPx(20f)
                colorRow.visibility = View.GONE
            }
            drawView.visibility = View.VISIBLE
            panel.visibility = View.VISIBLE
            updateToolButtonTints()
        } else {
            // L-S2: leaving Draw finishes the drawing — lock
            // this page (Done button and tapping Draw again
            // both leave Draw), so a later re-entry cannot
            // add or erase strokes on it. Leaving Erase does
            // not lock: erasing is still editing, and the
            // lock belongs to the finished drawing.
            if (leaving == ToolMode.DRAW) {
                val path = imagePath
                if (path != null && drawView.hasStrokes()) {
                    pageDrawLocked.add(path)
                }
            }
            storeCurrentOverlays()
            drawView.drawEnabled = false
            drawView.eraseMode = false
            // Keep the drawing on screen when this page has
            // one; hide the (empty) view only when there is
            // nothing to show.
            updateDrawViewVisibility()
            panel.visibility = View.GONE
            updateToolButtonTints()
        }
    }

    /** Show the DrawView when this page has a drawing (so it
     *  stays visible after Done), hide it when there is
     *  nothing to show. Never called while a tool is active
     *  — then the view is always up. */
    private fun updateDrawViewVisibility() {
        if (toolMode == ToolMode.DRAW || toolMode == ToolMode.ERASE) return
        val drawView = findViewById<DrawView>(R.id.drawView)
        drawView.drawEnabled = false
        drawView.visibility =
            if (drawView.hasStrokes()) View.VISIBLE else View.GONE
    }

    /** Tint the active tool's icon + label teal, the rest
     *  white. */
    private fun updateToolButtonTints() {
        val sky = getColor(R.color.scanner_sky_blue)
        val white = getColor(android.R.color.white)
        val drawActive = toolMode == ToolMode.DRAW
        val eraseActive = toolMode == ToolMode.ERASE
        findViewById<ImageView>(R.id.ivDrawIcon)
            .setColorFilter(if (drawActive) sky else white)
        findViewById<TextView>(R.id.tvDrawLabel)
            .setTextColor(if (drawActive) sky else white)
        findViewById<ImageView>(R.id.ivEraseIcon)
            .setColorFilter(if (eraseActive) sky else white)
        findViewById<TextView>(R.id.tvEraseLabel)
            .setTextColor(if (eraseActive) sky else white)
    }

    /** Build the pen colour dots and wire the draw panel. */
    private fun setupDrawPanel() {
        val row = findViewById<LinearLayout>(R.id.colorRow)
        // Small dots (v0.1.85): 24dp + 4dp gap, so the whole
        // panel (dots + Size + Undo + Clear + Done) fits the
        // screen and Clear / Done never hide off the edge.
        val dotSize = dpToPx(24f).toInt()
        val dotMargin = dpToPx(4f).toInt()
        for ((index, color) in drawColors.withIndex()) {
            val dot = ImageView(this)
            val params = LinearLayout.LayoutParams(dotSize, dotSize)
            params.marginEnd = dotMargin
            dot.layoutParams = params
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            dot.background = drawable
            drawDotViews.add(dot)
            drawDotDrawables.add(drawable)
            dot.setOnClickListener { selectDrawColor(index) }
            row.addView(dot)
        }
        selectDrawColor(drawColorIndex)
        updateDrawSizeLabel()
        // The draw panel's Size button also sets the eraser
        // radius in Erase mode (the eraser uses the same
        // size steps: S / M / L).
        findViewById<TextView>(R.id.btnDrawSize).setOnClickListener {
            drawSizeIndex = (drawSizeIndex + 1) % drawSizesDp.size
            updateDrawSizeLabel()
            val dv = findViewById<DrawView>(R.id.drawView)
            dv.strokeWidthPx = dpToPx(drawSizesDp[drawSizeIndex])
            dv.eraseRadiusPx = dpToPx(drawSizesDp[drawSizeIndex] * 2f)
        }
        findViewById<TextView>(R.id.btnDrawUndo).setOnClickListener {
            findViewById<DrawView>(R.id.drawView).undo()
        }
        findViewById<TextView>(R.id.btnDrawClear).setOnClickListener {
            findViewById<DrawView>(R.id.drawView).clearAll()
        }
        findViewById<TextView>(R.id.btnDrawDone).setOnClickListener {
            // Leave whichever tool is active (Draw or Erase);
            // the drawing stays visible on the page.
            if (toolMode != ToolMode.NONE) setToolMode(toolMode)
        }
    }

    private fun selectDrawColor(index: Int) {
        drawColorIndex = index
        findViewById<DrawView>(R.id.drawView).drawColor = drawColors[index]
        for ((i, drawable) in drawDotDrawables.withIndex()) {
            if (i == index) drawable.setStroke(dpToPx(3f).toInt(), Color.WHITE)
            else drawable.setStroke(0, Color.TRANSPARENT)
            drawDotViews[i].background = drawable
        }
    }

    private fun updateDrawSizeLabel() {
        val name = listOf("S", "M", "L")[drawSizeIndex]
        findViewById<TextView>(R.id.btnDrawSize).text = "Size: $name"
    }

    /** Open the signature pad: draw a signature, then place
     *  it on the page. */
    private fun openSignaturePad() {
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_signature)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        val pad = dialog.findViewById<DrawView>(R.id.signPad)
        // The pad's content is the pad itself. It must take
        // touches (v0.1.84 fix — the pad's DrawView has
        // drawEnabled=false by default, so in v0.1.83 the
        // signature could not be drawn at all: the pad opened
        // but no stroke ever appeared).
        pad.drawEnabled = true
        pad.post { pad.setContentSize(pad.width, pad.height) }
        pad.drawColor = Color.BLACK
        pad.strokeWidthPx = dpToPx(6f)
        dialog.findViewById<TextView>(R.id.btnSignPadClear).setOnClickListener {
            pad.clearAll()
        }
        dialog.findViewById<TextView>(R.id.btnSignPadCancel).setOnClickListener {
            dialog.dismiss()
        }
        dialog.findViewById<TextView>(R.id.btnSignPadUse).setOnClickListener {
            if (!pad.hasStrokes()) {
                Toast.makeText(this, "Draw your signature first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val sigBmp = pad.renderCroppedBitmap()
            dialog.dismiss()
            if (sigBmp == null) {
                Toast.makeText(this, "Couldn't read the signature", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            placeSignature(sigBmp)
        }
        dialog.show()
    }

    /** Put a signature bitmap on the current page: bottom
     *  right by default (35% of the page width), draggable
     *  after that. */
    private fun placeSignature(sigBmp: Bitmap) {
        val path = imagePath ?: return
        val bmp = bitmap ?: return
        // Multiple signatures per page (v0.1.92): the new one
        // is ADDED, never replacing the old ones. Each extra
        // signature starts a little higher, so they do not
        // stack exactly on top of each other.
        val list = pageSignatures.getOrPut(path) { mutableListOf() }
        val wFrac = 0.35f
        val hFrac = wFrac * sigBmp.height / sigBmp.width * bmp.width / bmp.height
        val shift = (list.size * 0.14f).coerceAtMost(0.5f)
        val top = (0.88f - hFrac - shift).coerceAtLeast(0.05f)
        val rect = floatArrayOf(0.60f, top, 0.95f, (top + hFrac).coerceAtMost(0.95f))
        list.add(PlacedOverlay(sigBmp, rect))
        layoutSignatureOverlay()
        findViewById<View>(R.id.signPanel).visibility = View.VISIBLE
        // Persist it (v0.1.84) — the next Enhance run loads
        // it back from the store.
        writeOverlaysToStore(path)
    }

    /** Position the signature overlays from their stored
     *  normalized rects (and show / hide them). One
     *  ImageView per signature, rebuilt each time (v0.1.92),
     *  so any number of signatures can sit on the page. */
    private fun layoutSignatureOverlay() {
        val path = imagePath
        val sigs = if (path == null) null else pageSignatures[path]
        val frame = findViewById<FrameLayout>(R.id.pageFrame)
        // Drop the old views first, then add one per signature.
        for (view in signatureViews) frame.removeView(view)
        signatureViews.clear()
        if (sigs.isNullOrEmpty() || bitmap == null) return
        val r = displayedRect()
        for (sig in sigs) {
            val rect = sig.rectNorm
            val w = ((rect[2] - rect[0]) * r[2]).toInt().coerceAtLeast(1)
            val h = ((rect[3] - rect[1]) * r[3]).toInt().coerceAtLeast(1)
            val overlay = ImageView(this)
            overlay.setImageBitmap(sig.bitmap)
            val params = FrameLayout.LayoutParams(w, h)
            params.leftMargin = (r[0] + rect[0] * r[2]).toInt()
            params.topMargin = (r[1] + rect[1] * r[3]).toInt()
            overlay.layoutParams = params
            frame.addView(overlay)
            signatureViews.add(overlay)
            attachSignatureDrag(overlay, sig)
        }
    }

    /** Drag a placed overlay (signature) around the page.
     *  The stored normalized rect follows the finger,
     *  clamped inside the page. [onEraseTap] runs when the
     *  overlay is tapped while the Erase tool is active
     *  (v0.1.87): Erase applies to everything drawn on the
     *  screen, so tapping a placed signature in Erase mode
     *  removes THAT signature. */
    private fun setupOverlayDrag(
        overlay: View,
        placement: PlacedOverlay,
        onEraseTap: (() -> Unit)? = null
    ) {
        overlay.setOnTouchListener { _, event ->
            val frame = findViewById<View>(R.id.pageFrame)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // Erase mode: tapping the overlay erases
                    // it (removes it), instead of dragging it.
                    if (toolMode == ToolMode.ERASE && onEraseTap != null) {
                        onEraseTap()
                        return@setOnTouchListener true
                    }
                    // Locked (Done tapped, v0.1.96): the
                    // overlay is FIXED — it does not drag any
                    // more. Let the touch pass through (swipe).
                    if (placement.locked) return@setOnTouchListener false
                    overlayDragOffsetX = event.x
                    overlayDragOffsetY = event.y
                    overlayDragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!overlayDragging) return@setOnTouchListener false
                    val r = displayedRect()
                    val rect = placement.rectNorm
                    val wFrac = rect[2] - rect[0]
                    val hFrac = rect[3] - rect[1]
                    // The finger's position in the frame, minus
                    // where it grabbed the overlay, is the
                    // overlay's new top-left. Convert it to a
                    // normalized top-left, clamped so the
                    // overlay stays on the page.
                    val loc = IntArray(2)
                    frame.getLocationOnScreen(loc)
                    val fx = event.rawX - loc[0] - overlayDragOffsetX
                    val fy = event.rawY - loc[1] - overlayDragOffsetY
                    rect[0] = ((fx - r[0]) / r[2]).coerceIn(0f, 1f - wFrac)
                    rect[1] = ((fy - r[1]) / r[3]).coerceIn(0f, 1f - hFrac)
                    rect[2] = rect[0] + wFrac
                    rect[3] = rect[1] + hFrac
                    val params = overlay.layoutParams as FrameLayout.LayoutParams
                    params.leftMargin = fx.toInt()
                    params.topMargin = fy.toInt()
                    overlay.layoutParams = params
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    overlayDragging = false
                    // The overlay moved — persist its new spot
                    // (v0.1.84) so a later Enhance run finds it
                    // where the user left it.
                    val p = imagePath
                    if (p != null) writeOverlaysToStore(p)
                    true
                }
                else -> false
            }
        }
    }

    /** Attach dragging to one signature view (v0.1.92):
     *  dragging moves THAT signature; tapping it in Erase
     *  mode removes THAT signature. */
    private fun attachSignatureDrag(overlay: View, sig: PlacedOverlay) {
        setupOverlayDrag(
            overlay,
            sig,
            onEraseTap = { removeSignature(sig) }
        )
    }

    private fun setupTextDrag() {
        // Drag the whole text BOX to move the text (the box
        // is the touch target now, not the bare image).
        // A tap on the plain text selects it again (v0.1.86):
        // the box + X + handle come back, so it can be
        // adjusted or deleted.
        val box = findViewById<View>(R.id.textBoxContainer)
        box.setOnTouchListener { _, event ->
            val path = imagePath ?: return@setOnTouchListener false
            val txt = selectedText ?: return@setOnTouchListener false
            val frame = findViewById<View>(R.id.pageFrame)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // Erase mode: tapping the text erases it
                    // (removes it), instead of selecting or
                    // dragging it (v0.1.87).
                    if (toolMode == ToolMode.ERASE) {
                        removeText(txt)
                        return@setOnTouchListener true
                    }
                    // Locked (Done tapped, v0.1.96): the text
                    // is FIXED — it does not select or drag
                    // any more. Let the touch pass through.
                    if (txt.locked) return@setOnTouchListener false
                    if (!textSelected) {
                        textSelected = true
                        layoutTextOverlay()
                        findViewById<View>(R.id.textPanel).visibility = View.VISIBLE
                    }
                    overlayDragOffsetX = event.x
                    overlayDragOffsetY = event.y
                    overlayDragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!overlayDragging) return@setOnTouchListener false
                    val r = displayedRect()
                    val rect = txt.rectNorm
                    val wFrac = rect[2] - rect[0]
                    val hFrac = rect[3] - rect[1]
                    val pad = dpToPx(6f)
                    // The box's top-left, minus where the
                    // finger grabbed it, is the box's new spot.
                    // The TEXT sits 6dp inside the box, so add
                    // the padding back to get the text's spot.
                    val loc = IntArray(2)
                    frame.getLocationOnScreen(loc)
                    val fx = event.rawX - loc[0] - overlayDragOffsetX
                    val fy = event.rawY - loc[1] - overlayDragOffsetY
                    rect[0] = ((fx + pad - r[0]) / r[2]).coerceIn(0f, 1f - wFrac)
                    rect[1] = ((fy + pad - r[1]) / r[3]).coerceIn(0f, 1f - hFrac)
                    rect[2] = rect[0] + wFrac
                    rect[3] = rect[1] + hFrac
                    layoutTextOverlay()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    overlayDragging = false
                    val p = imagePath
                    if (p != null) writeOverlaysToStore(p)
                    true
                }
                else -> false
            }
        }
    }

    /** Resize the text box by dragging its bottom-right
     *  handle (Word-style): the box grows / shrinks from its
     *  top-left, and the text scales with it. The width and
     *  height scale together (the text keeps its shape). */
    private fun setupTextResize() {
        val handle = findViewById<View>(R.id.btnTextResize)
        var startX = 0f
        var startY = 0f
        var startW = 0f
        var startH = 0f
        var resizing = false
        handle.setOnTouchListener { _, event ->
            val path = imagePath ?: return@setOnTouchListener false
            val txt = selectedText ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // Locked (Done tapped, v0.1.96): the text
                    // is FIXED — it does not resize any more.
                    if (txt.locked) return@setOnTouchListener false
                    val r = displayedRect()
                    startX = event.rawX
                    startY = event.rawY
                    startW = (txt.rectNorm[2] - txt.rectNorm[0]) * r[2]
                    startH = (txt.rectNorm[3] - txt.rectNorm[1]) * r[3]
                    resizing = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!resizing) return@setOnTouchListener false
                    val r = displayedRect()
                    // Grow by the bigger of the two drags, so
                    // the text scales evenly (no squashing).
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    val delta = maxOf(dx, dy)
                    val newW = (startW + delta).coerceIn(40f, r[2])
                    val newH = startH * (newW / startW)
                    val rect = txt.rectNorm
                    rect[2] = (rect[0] + newW / r[2]).coerceAtMost(1f)
                    rect[3] = (rect[1] + newH / r[3]).coerceAtMost(1f)
                    layoutTextOverlay()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    resizing = false
                    val p = imagePath
                    if (p != null) writeOverlaysToStore(p)
                    true
                }
                else -> false
            }
        }
    }

    /** Remove ONE signature (v0.1.92): the one passed in
     *  (Erase tap on it), or — when none is passed, from the
     *  sign panel's Remove button — the most recent one.
     *  The others stay. */
    private fun removeSignature(sig: PlacedOverlay? = null) {
        val path = imagePath ?: return
        val list = pageSignatures[path] ?: return
        val target = sig ?: list.lastOrNull() ?: return
        list.remove(target)
        target.bitmap.recycle()
        if (list.isEmpty()) {
            pageSignatures.remove(path)
            findViewById<View>(R.id.signPanel).visibility = View.GONE
        }
        layoutSignatureOverlay()
        writeOverlaysToStore(path)
    }

    // ---------- Add Text ----------

    // Text sizes (sp) for the Add Text dialog: Small / Medium / Large.
    private val addTextSizesSp = listOf(18f, 28f, 40f)
    private var addTextSizeIndex = 1
    private val addTextColors = listOf(
        Color.BLACK, Color.parseColor("#D32F2F"), Color.parseColor("#1976D2"),
        Color.parseColor("#388E3C"), Color.parseColor("#03A9F4")
    )
    private var addTextColorIndex = 0

    /** Open the Add Text dialog: type the words, pick a size
     *  and a colour, then place the text on the page. */
    private fun openAddTextDialog() {
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_add_text)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        val etText = dialog.findViewById<EditText>(R.id.etAddText)
        val sizeViews = listOf(
            dialog.findViewById<TextView>(R.id.tvTextSizeS),
            dialog.findViewById<TextView>(R.id.tvTextSizeM),
            dialog.findViewById<TextView>(R.id.tvTextSizeL)
        )
        fun refreshSizeButtons() {
            for ((i, v) in sizeViews.withIndex()) {
                if (i == addTextSizeIndex) {
                    v.setBackgroundColor(getColor(R.color.scanner_sky_blue))
                    v.setTextColor(Color.WHITE)
                } else {
                    v.setBackgroundColor(Color.parseColor("#E0E0E0"))
                    v.setTextColor(Color.BLACK)
                }
            }
        }
        for ((i, v) in sizeViews.withIndex()) {
            v.setOnClickListener { addTextSizeIndex = i; refreshSizeButtons() }
        }
        refreshSizeButtons()
        // Colour dots, built in code like the draw panel's.
        val colorRow = dialog.findViewById<LinearLayout>(R.id.textColorRow)
        val dotSize = dpToPx(28f).toInt()
        val dotMargin = dpToPx(6f).toInt()
        val dotViews = mutableListOf<ImageView>()
        val dotDrawables = mutableListOf<GradientDrawable>()
        for ((index, color) in addTextColors.withIndex()) {
            val dot = ImageView(this)
            val params = LinearLayout.LayoutParams(dotSize, dotSize)
            params.marginEnd = dotMargin
            dot.layoutParams = params
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            dot.background = drawable
            dotViews.add(dot)
            dotDrawables.add(drawable)
            dot.setOnClickListener {
                addTextColorIndex = index
                for ((i, d) in dotDrawables.withIndex()) {
                    if (i == index) d.setStroke(dpToPx(3f).toInt(), Color.WHITE)
                    else d.setStroke(0, Color.TRANSPARENT)
                    dotViews[i].background = d
                }
            }
            colorRow.addView(dot)
        }
        for ((i, d) in dotDrawables.withIndex()) {
            if (i == addTextColorIndex) d.setStroke(dpToPx(3f).toInt(), Color.WHITE)
            else d.setStroke(0, Color.TRANSPARENT)
            dotViews[i].background = d
        }
        dialog.findViewById<TextView>(R.id.btnAddTextCancel).setOnClickListener {
            dialog.dismiss()
        }
        dialog.findViewById<TextView>(R.id.btnAddTextAdd).setOnClickListener {
            val text = etText.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, "Type the text first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val textBmp = renderTextBitmap(
                text, addTextSizesSp[addTextSizeIndex], addTextColors[addTextColorIndex]
            )
            dialog.dismiss()
            if (textBmp == null) {
                Toast.makeText(this, "Couldn't make the text", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            placeText(textBmp)
        }
        dialog.show()
    }

    /** Render typed text onto a transparent bitmap, at a
     *  size that reads well on the page. */
    private fun renderTextBitmap(text: String, sizeSp: Float, color: Int): Bitmap? {
        val density = resources.displayMetrics.density
        val sizePx = sizeSp * density
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            this.color = color
            typeface = Typeface.DEFAULT_BOLD
        }
        val w = paint.measureText(text).toInt().coerceAtLeast(1)
        val fm = paint.fontMetrics
        val h = (fm.bottom - fm.top).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w + 8, h + 8, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawText(text, 4f, 4f - fm.top, paint)
        return bmp
    }

    /** Put a text bitmap on the current page: centred near
     *  the top by default (30% of the page width), draggable
     *  after that. */
    private fun placeText(textBmp: Bitmap) {
        val path = imagePath ?: return
        val bmp = bitmap ?: return
        // APPEND (v0.1.107) — the old code recycled the
        // page's single text here, so a second text DELETED
        // the first. Now every text stays; the new one stacks
        // a little lower so it never lands exactly on top of
        // the last one (like the signature shift, v0.1.92).
        val list = pageTexts.getOrPut(path) { mutableListOf() }
        val wFrac = 0.30f
        val hFrac = wFrac * textBmp.height / textBmp.width * bmp.width / bmp.height
        val shift = minOf(list.size * 0.12f, 0.4f)
        val top = minOf(0.10f + shift, 1f - hFrac).coerceAtLeast(0.02f)
        val rect = floatArrayOf(0.35f, top, 0.35f + wFrac, top + hFrac)
        val placed = PlacedOverlay(textBmp, rect)
        list.add(placed)
        // Just placed — it is selected, so the box + X +
        // handle show for adjusting (v0.1.86).
        selectedText = placed
        textSelected = true
        layoutTextOverlay()
        findViewById<View>(R.id.textPanel).visibility = View.VISIBLE
        // Persist it (v0.1.84) — the next Enhance run loads
        // it back from the store.
        writeOverlaysToStore(path)
    }

    /** Position the text box (Word-style, v0.1.85/86) from
     *  its stored normalized rect (and show / hide it). The
     *  box wraps the text with a teal border + 6dp padding,
     *  so the box is a little bigger than the text itself —
     *  the box's top-left sits 6dp up-left of the text's.
     *
     *  The border, the X and the resize handle show ONLY
     *  while the text is selected (v0.1.86). When it is not
     *  selected, the same container shows just the plain
     *  text — no border, no X, no handle. */
    /** Position the texts (Word-style, v0.1.85/86) from
     *  their stored normalized rects (and show / hide them).
     *  (v0.1.107) Every NON-selected text gets its own plain
     *  ImageView in pageFrame (like signatures, v0.1.92) —
     *  tap one to select it. The SELECTED text lives in the
     *  static textBoxContainer, which wraps it with a teal
     *  border + 6dp padding, so the box is a little bigger
     *  than the text itself — the box's top-left sits 6dp
     *  up-left of the text's.
     *
     *  The border, the X and the resize handle show ONLY
     *  while a text is selected (v0.1.86). When none is
     *  selected, every text shows plain — no border, no X,
     *  no handle. */
    private fun layoutTextOverlay() {
        val path = imagePath
        val list = if (path == null) null else pageTexts[path]
        val frame = findViewById<FrameLayout>(R.id.pageFrame)
        // Drop the old plain-text views first, then add one
        // per NON-selected text.
        for (view in textViews) frame.removeView(view)
        textViews.clear()
        val box = findViewById<View>(R.id.textBoxContainer)
        val overlay = findViewById<ImageView>(R.id.ivTextOverlay)
        val del = findViewById<View>(R.id.btnTextDelete)
        val res = findViewById<View>(R.id.btnTextResize)
        if (list.isNullOrEmpty() || bitmap == null) {
            box.visibility = View.GONE
            del.visibility = View.GONE
            res.visibility = View.GONE
            return
        }
        val pad = dpToPx(6f).toInt()
        val r = displayedRect()
        val sel = selectedText
        // Plain views for every text that is NOT selected.
        for (txt in list) {
            if (txt === sel) continue
            val rect = txt.rectNorm
            val w = ((rect[2] - rect[0]) * r[2]).toInt().coerceAtLeast(1)
            val h = ((rect[3] - rect[1]) * r[3]).toInt().coerceAtLeast(1)
            val view = ImageView(this)
            view.setImageBitmap(txt.bitmap)
            val params = FrameLayout.LayoutParams(w, h)
            params.leftMargin = (r[0] + rect[0] * r[2]).toInt()
            params.topMargin = (r[1] + rect[1] * r[3]).toInt()
            view.layoutParams = params
            frame.addView(view)
            textViews.add(view)
            attachTextTap(view, txt)
        }
        // The selected text goes in the box (or hides it).
        if (sel == null || !list.contains(sel)) {
            box.visibility = View.GONE
            del.visibility = View.GONE
            res.visibility = View.GONE
            return
        }
        val rect = sel.rectNorm
        val tw = ((rect[2] - rect[0]) * r[2]).toInt().coerceAtLeast(1)
        val th = ((rect[3] - rect[1]) * r[3]).toInt().coerceAtLeast(1)
        // The text bitmap fills the box's inside (the box's
        // padding is the 6dp border gap).
        overlay.layoutParams = FrameLayout.LayoutParams(tw, th)
        if (overlay.drawable == null || overlay.getTag(R.id.ivTextOverlay) !== sel.bitmap) {
            overlay.setImageBitmap(sel.bitmap)
            overlay.setTag(R.id.ivTextOverlay, sel.bitmap)
        }
        val params = FrameLayout.LayoutParams(tw + pad * 2, th + pad * 2)
        params.leftMargin = (r[0] + rect[0] * r[2]).toInt() - pad
        params.topMargin = (r[1] + rect[1] * r[3]).toInt() - pad
        box.layoutParams = params
        // Editing tools only while selected.
        if (textSelected) {
            box.setBackgroundResource(R.drawable.bg_text_box)
            // The X and the handle live in pageFrame (v0.1.91),
            // straddling the box's corners: each 32dp button is
            // centred on its corner, half outside the box and
            // fully inside pageFrame, so it is visible AND
            // touchable.
            val half = dpToPx(16f).toInt()
            val boxLeft = params.leftMargin
            val boxTop = params.topMargin
            val boxRight = boxLeft + tw + pad * 2
            val boxBottom = boxTop + th + pad * 2
            val delParams = FrameLayout.LayoutParams(dpToPx(32f).toInt(), dpToPx(32f).toInt())
            delParams.leftMargin = boxRight - half
            delParams.topMargin = boxTop - half
            del.layoutParams = delParams
            del.visibility = View.VISIBLE
            val resParams = FrameLayout.LayoutParams(dpToPx(32f).toInt(), dpToPx(32f).toInt())
            resParams.leftMargin = boxRight - half
            resParams.topMargin = boxBottom - half
            res.layoutParams = resParams
            res.visibility = View.VISIBLE
        } else {
            box.background = null
            del.visibility = View.GONE
            res.visibility = View.GONE
        }
        box.visibility = View.VISIBLE
    }

    /** Tap a plain (unselected) text to select it (v0.1.107):
     *  the box + X + handle come back on THAT text, so it can
     *  be adjusted or deleted. Erase-tap removes THAT text. */
    private fun attachTextTap(view: View, txt: PlacedOverlay) {
        view.setOnTouchListener { _, event ->
            if (event.action != MotionEvent.ACTION_DOWN) return@setOnTouchListener false
            if (toolMode == ToolMode.ERASE) {
                removeText(txt)
                return@setOnTouchListener true
            }
            if (txt.locked) return@setOnTouchListener false
            selectedText = txt
            textSelected = true
            layoutTextOverlay()
            findViewById<View>(R.id.textPanel).visibility = View.VISIBLE
            true
        }
    }


    /** Remove ONE text (v0.1.107): the one passed in (Erase
     *  tap on it, or the X on its box), or — when none is
     *  passed, from the text panel's Remove button — the
     *  SELECTED one, or the most recent when nothing is
     *  selected. The others stay. */
    private fun removeText(txt: PlacedOverlay? = null) {
        val path = imagePath ?: return
        val list = pageTexts[path] ?: return
        val target = txt ?: selectedText ?: list.lastOrNull() ?: return
        list.remove(target)
        target.bitmap.recycle()
        if (selectedText === target) {
            selectedText = null
            textSelected = false
        }
        if (list.isEmpty()) {
            findViewById<View>(R.id.textPanel).visibility = View.GONE
        }
        layoutTextOverlay()
        writeOverlaysToStore(path)
    }


    // ---------- Overlay persistence (v0.1.84) ----------

    /** Save an overlay bitmap (signature / text) as a PNG
     *  under filesDir (v0.1.364 M6 — the cache dir's expiry
     *  deleted overlay PNGs while a draft still referenced
     *  them, so process-death restore lost sign/text), so it
     *  survives across Enhance sessions and process death.
     *  Returns the file path, or null on failure. */
    private fun saveOverlayBitmap(bitmap: Bitmap, prefix: String): String? {
        return try {
            val file = OverlayStore.overlayFile(filesDir, prefix)
            // S-M14: check the compress result — a failed
            // write used to return the path of an empty file,
            // which the store then treated as a real overlay.
            var wrote = false
            file.outputStream().use { stream ->
                wrote = bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            if (!wrote || !file.exists() || file.length() <= 0) {
                try { file.delete() } catch (_: Throwable) { }
                null
            } else {
                file.absolutePath
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Load every page's overlays from the shared store
     *  (v0.1.84): the drawing, signature and text made in an
     *  earlier Enhance run (a thumbnail review) come back, so
     *  they are still on the page when this run opens. */
    private fun loadOverlaysFromStore() {
        for (rawPath in allPages) {
            val data = OverlayStore.get(rawPath) ?: continue
            if (data.strokes.isNotEmpty()) {
                pageDrawings[rawPath] = data.strokes.toMutableList()
            }
            if (data.signatureFiles.isNotEmpty()) {
                val sigs = mutableListOf<PlacedOverlay>()
                for ((i, file) in data.signatureFiles.withIndex()) {
                    val rect = data.signatureRects.getOrNull(i) ?: continue
                    val sigBmp = BitmapFactory.decodeFile(file) ?: continue
                    // Restored overlays were already placed
                    // and Done'd before — they come back FIXED
                    // (v0.1.96), not draggable.
                    sigs.add(PlacedOverlay(sigBmp, rect.copyOf(), locked = true))
                }
                if (sigs.isNotEmpty()) pageSignatures[rawPath] = sigs
            }
            if (data.textFiles.isNotEmpty()) {
                val txts = mutableListOf<PlacedOverlay>()
                for ((i, file) in data.textFiles.withIndex()) {
                    val rect = data.textRects.getOrNull(i) ?: continue
                    val txtBmp = BitmapFactory.decodeFile(file) ?: continue
                    txts.add(PlacedOverlay(txtBmp, rect.copyOf(), locked = true))
                }
                if (txts.isNotEmpty()) pageTexts[rawPath] = txts
            }
        }
    }

    /** Write one page's overlays to the shared store
     *  (v0.1.84), so a later Enhance run finds them. The
     *  signature / text bitmaps are saved as PNG files first
     *  (the file is the source of truth, so the in-memory
     *  bitmap can be recycled freely). */
    private fun writeOverlaysToStore(rawPath: String) {
        val strokes = pageDrawings[rawPath]?.toList() ?: emptyList()
        val sigs = pageSignatures[rawPath]
        val txts = pageTexts[rawPath]
        val sigFiles = mutableListOf<String>()
        val sigRects = mutableListOf<FloatArray>()
        if (!sigs.isNullOrEmpty()) {
            for (sig in sigs) {
                val file = saveOverlayBitmap(sig.bitmap, "sig") ?: continue
                sigFiles.add(file)
                sigRects.add(sig.rectNorm.copyOf())
            }
        }
        val txtFiles = mutableListOf<String>()
        val txtRects = mutableListOf<FloatArray>()
        if (!txts.isNullOrEmpty()) {
            for (txt in txts) {
                val file = saveOverlayBitmap(txt.bitmap, "text") ?: continue
                txtFiles.add(file)
                txtRects.add(txt.rectNorm.copyOf())
            }
        }
        // Keep the store entry only when there is something.
        if (strokes.isEmpty() && sigFiles.isEmpty() && txtFiles.isEmpty()) {
            OverlayStore.remove(rawPath)
        } else {
            OverlayStore.put(
                rawPath,
                OverlayStore.OverlayData(strokes, sigFiles, sigRects, txtFiles, txtRects)
            )
        }
    }

    /** Write every page's overlays to the shared store. */
    private fun writeAllOverlaysToStore() {
        for (rawPath in allPages) writeOverlaysToStore(rawPath)
    }

    // ---------- end overlay persistence ----------

    // ---------- end Draw + Sign ----------

    private fun save() {
        // M-S1: ignore a second tick while a save is running
        // — double-tapping used to run two full saves.
        // S-H2: also ignore a tick mid-rotate — the guard was
        // one-sided (rotateLeft blocked during a save, but
        // save did not block during a rotate), so a save
        // tapped mid-rotate snapshotted the OLD unrotated
        // bitmap, and the rotate's completion recycled that
        // same bitmap under the save thread (use-after-recycle
        // → native crash risk).
        if (isSaving || rotateInFlight) {
            Toast.makeText(
                this,
                if (isSaving) "Saving — please wait" else "Rotating — please wait",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        // The page must have loaded — without its bitmap the
        // overlays / filters have nothing to attach to.
        if (bitmap == null) {
            Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
            return
        }
        val currentPath = imagePath
        // L-S7: read the document name on the UI thread
        // BEFORE the background thread starts — EditText is
        // not thread-safe, so the thread must never touch it.
        val docName = findViewById<EditText>(R.id.etDocName).text.toString()
            .trim().ifEmpty { "Femilaa Scan" }
        val safeName = docName.replace(Regex("[^A-Za-z0-9 _.-]"), "_")
        // Keep the on-screen drawing in this page's slot
        // before the background thread reads it.
        storeCurrentOverlays()
        // Persist every page's overlays (v0.1.84) — the next
        // Enhance run (Done after a review) loads them back,
        // so nothing made here is lost.
        writeAllOverlaysToStore()
        // "Apply to all pages" ticked: the current page's
        // filter goes on every page. Unticked: each page keeps
        // the filter picked for it while swiping (default
        // NO_SHADOW for a page never touched).
        val applyAll = findViewById<CheckBox>(R.id.cbApplyAll).isChecked && allPages.size > 1
        val currentFilter = selectedFilter
        // Snapshot the drawings + signatures + texts now (on
        // the UI thread) — the background thread must not read
        // the live maps while the user could still be drawing.
        val drawingsSnapshot = pageDrawings.mapValues { it.value.toList() }
        val signaturesSnapshot = pageSignatures.toMap()
        val textsSnapshot = pageTexts.mapValues { it.value.toList() }
        // M-S2: snapshot each page's own adjustments too.
        val adjustmentsSnapshot = allPages.associateWith { adjustmentsFor(it) }
        isSaving = true
        findViewById<ImageButton>(R.id.btnSave).isEnabled = false
        val thread = Thread {
            try {
                // Every page is enhanced from its SOURCE file
                // into a NEW file (v0.1.77) — never re-encoded
                // in place. The old code overwrote the other
                // pages' files, so opening Enhance again on an
                // already-filtered page applied the filter a
                // second time and the image came out
                // overexposed; and the review launcher put the
                // enhanced file in the wrong slot. Now each page
                // is filtered exactly once, from its raw file,
                // and the caller matches each new file to its
                // source path. A page that fails is left out —
                // it must never block the save.
                val enhancedPaths = ArrayList<String>()
                val sourcePaths = ArrayList<String>()
                var currentEnhanced: String? = null
                for ((index, path) in allPages.withIndex()) {
                    val pageFilter = if (applyAll) {
                        currentFilter
                    } else {
                        pageFilters[path] ?: ImageEnhancer.Filter.NO_SHADOW
                    }
                    // S-H5: every page is decoded from its
                    // file here, full-res, one at a time and
                    // recycled right after — including the
                    // current page. The in-memory bitmap is
                    // only a 2048px preview (and the rotation
                    // is already persisted to the file by
                    // rotateLeft), so saving from it would
                    // silently cap the saved page at 2048px.
                    val pageBmp = BitmapFactory.decodeFile(path)
                    if (pageBmp == null) continue
                    try {
                        val filtered = ImageEnhancer.apply(pageBmp, pageFilter)
                        // M-S2: this page's own adjustments —
                        // "Apply to all" governs the filter
                        // only, never the sliders.
                        val (pageB, pageC, pageS) =
                            adjustmentsSnapshot[path] ?: Triple(0f, 1f, 40f)
                        var final = ImageEnhancer.applyAdjustments(
                            filtered, pageB, pageC, pageS
                        )
                        if (final != filtered) filtered.recycle()
                        // Draw + Sign + Text (v0.1.82/83): the
                        // drawing, the placed signature and
                        // the placed text go ON TOP of the
                        // filtered page, so they stay crisp.
                        // `final` is always a fresh bitmap (never
                        // the input), so copying + recycling it
                        // is safe.
                        val strokes = drawingsSnapshot[path]
                        val sigs = signaturesSnapshot[path]
                        val txts = textsSnapshot[path]
                        if (!strokes.isNullOrEmpty() || !sigs.isNullOrEmpty() || !txts.isNullOrEmpty()) {
                            val composited =
                                final.copy(Bitmap.Config.ARGB_8888, true)
                            final.recycle()
                            val canvas = Canvas(composited)
                            if (!strokes.isNullOrEmpty()) {
                                DrawView.renderStrokesToBitmap(
                                    strokes, composited.width, composited.height
                                )?.let { overlay ->
                                    canvas.drawBitmap(overlay, 0f, 0f, null)
                                    overlay.recycle()
                                }
                            }
                            if (!sigs.isNullOrEmpty()) {
                                for (sig in sigs) {
                                    val r = sig.rectNorm
                                    val dst = RectF(
                                        r[0] * composited.width,
                                        r[1] * composited.height,
                                        r[2] * composited.width,
                                        r[3] * composited.height
                                    )
                                    canvas.drawBitmap(sig.bitmap, null, dst, null)
                                }
                            }
                            if (!txts.isNullOrEmpty()) {
                                for (txt in txts) {
                                    val r = txt.rectNorm
                                    val dst = RectF(
                                        r[0] * composited.width,
                                        r[1] * composited.height,
                                        r[2] * composited.width,
                                        r[3] * composited.height
                                    )
                                    canvas.drawBitmap(txt.bitmap, null, dst, null)
                                }
                            }
                            final = composited
                        }
                        val out = File(
                            cacheDir,
                            "scan_enhanced_${System.currentTimeMillis()}_$index.jpg"
                        )
                        // S-M14: Bitmap.compress() returns
                        // false on failure — an unchecked
                        // failure used to leave an empty /
                        // partial file that callers accepted on
                        // exists() alone, so a corrupt page
                        // flowed into the PDF tiers. A failed
                        // write is deleted and the page is left
                        // out (it must never block the save).
                        var wrote = false
                        try {
                            out.outputStream().use { stream ->
                                // Near-lossless (95) — the PDF tiers
                                // re-encode from this file, so it
                                // must keep full quality.
                                wrote = final.compress(Bitmap.CompressFormat.JPEG, 95, stream)
                            }
                        } catch (_: Throwable) {
                            wrote = false
                        }
                        final.recycle()
                        pageBmp.recycle()
                        if (!wrote || !out.exists() || out.length() <= 0) {
                            try { out.delete() } catch (_: Throwable) { }
                            continue
                        }
                        enhancedPaths.add(out.absolutePath)
                        // H16: the source the caller matches is
                        // the ORIGINAL raw path — a re-cropped
                        // page still belongs to its raw page,
                        // so the caller can place the enhanced
                        // file in the right slot. The enhanced
                        // file itself was built from the new
                        // cropped file above.
                        sourcePaths.add(recropSources[path] ?: path)
                        if (path == currentPath) currentEnhanced = out.absolutePath
                    } catch (_: Throwable) {
                        // S-H5: pageBmp is always a fresh
                        // decode from the page's file now (never
                        // the shared in-memory bitmap), so it is
                        // always safe to recycle here.
                        try { pageBmp.recycle() } catch (_: Throwable) { }
                    }
                }
                runOnUiThread {
                    // M-S1: the work is done — clear the guard
                    // before finishing, so onDestroy may
                    // recycle the bitmaps again.
                    isSaving = false
                    saveThread = null
                    // S-H3: no page enhanced — return NO result
                    // (RESULT_CANCELED) and stay here, so the
                    // caller keeps the raw pages instead of
                    // silently proceeding with zero enhanced
                    // pages. The filters / overlays are intact,
                    // so the user can retry.
                    if (enhancedPaths.isEmpty()) {
                        findViewById<ImageButton>(R.id.btnSave).isEnabled = true
                        Toast.makeText(
                            this, "Couldn't enhance any page — nothing saved",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@runOnUiThread
                    }
                    val data = Intent()
                    data.putExtra(EXTRA_ENHANCED_PATH, currentEnhanced)
                    data.putStringArrayListExtra(EXTRA_ENHANCED_PATHS, enhancedPaths)
                    data.putStringArrayListExtra(EXTRA_ENHANCED_SOURCE_PATHS, sourcePaths)
                    data.putExtra("doc_name", safeName)
                    setResult(RESULT_OK, data)
                    finish()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    isSaving = false
                    saveThread = null
                    findViewById<ImageButton>(R.id.btnSave).isEnabled = true
                    Toast.makeText(this, "Save failed — try again", Toast.LENGTH_SHORT).show()
                }
            }
        }
        saveThread = thread
        thread.start()
    }

    override fun onPause() {
        super.onPause()
        // v0.1.364 (M6): persist the in-progress overlays
        // with the draft when backgrounded, so process death
        // after this point restores sign/text/draw too — not
        // only at Done / swipe / save. Skipped mid-load for
        // the same reason as finishIfNotSaving.
        try {
            if (!loadInFlight && imagePath != null) {
                storeCurrentOverlays()
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // M-S1: a save in flight is still filtering and
        // drawing from these bitmaps — do not recycle them
        // under it. The bitmaps are reclaimed by GC once the
        // save thread ends.
        if (isSaving) return
        bitmap?.recycle()
        previewBitmap?.recycle()
        currentPreview?.recycle()
        for (sigs in pageSignatures.values) for (sig in sigs) sig.bitmap.recycle()
        for (list in pageTexts.values) for (txt in list) txt.bitmap.recycle()
    }
}
