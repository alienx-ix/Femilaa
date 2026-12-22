package com.hakunaa.app.pdf

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.TextViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Collections
import com.google.android.material.button.MaterialButton
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.SharedFiles
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.image.ImageCompressor
import com.hakunaa.app.image.ImageToPdfActivity
import com.hakunaa.app.image.SavedDialog
import com.hakunaa.app.ui.EXTRA_OPEN_TOOL
import com.hakunaa.app.ui.EXTRA_SHOW_INTRO
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PDF Tools menu (v0.1.149): single screen, NO scroll.
 * Top 4 featured cards in 2x2 (Smart / Lossless Compress, Merge /
 * Split), then 12 tools in a 3-per-row grid in the user's order.
 * All 16 cards share the real screen height by weight.
 *
 * File pick (v0.1.149, Image Tools pattern): NO file-pick control
 * at the top of the menu. Each tool opens its own file picker
 * when tapped. Sign PDF opens as a full-screen overlay inside
 * this activity (no new Activity, no Manifest change). Smart
 * Compress shows 5 levels + a Custom size section in an overlay.
 * Image Tools and Scanner are untouched.
 */
class PdfToolsActivity : AppCompatActivity() {

    // Single-PDF picker, shared by every tool (one callback at a
    // time — each tool sets it right before launching).
    private var singlePdfCallback: ((Uri) -> Unit)? = null
    private val pickSinglePdf =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) singlePdfCallback?.invoke(uri)
            singlePdfCallback = null
        }

    // Multi-PDF picker, for Merge only.
    private var multiPdfCallback: ((List<Uri>) -> Unit)? = null
    private val pickPdfs =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            multiPdfCallback?.invoke(uris)
            multiPdfCallback = null
        }


    // Generic full-screen tool overlay (v0.1.153, priority #1):
    // EVERY tool screen is built on newToolOverlay() — one overlay
    // at a time, dismissed by Back or its own X button. Bitmaps
    // created for the screen are tracked here and recycled on
    // dismiss so big PDFs never leak memory.
    private var genericOverlay: View? = null
    private var genericOverlayBitmaps = mutableListOf<Bitmap>()
    // v0.1.257 (user 2026-12-03 20:23 IST: "Global aa fix panu..
    // Entha file unsave nale.. Cache ku varanum.. Save na.
    // Device la save agitu, Files la katanum"): the result file
    // currently shown on the generic result screen
    // (showPdfResultScreen). dismissGenericOverlay moves it to
    // Cache when it was NOT saved, so no unsaved PDF result is
    // ever lost or stranded in the pdf/ subdir.
    private var genericResultFile: File? = null
    // v0.1.258 (user 2026-12-03 21:02 IST: "And.. Mela X press
    // pana tool vitu exit ilaa.. Just back ponum." + 21:03 IST:
    // "Intha screen vitu back pona.. Tool close ila Previous
    // screen than varanum."): when the Sign PDF draw pad is open,
    // X / system Back must go BACK to the preview screen — NOT
    // exit the tool. showSignScreen sets this to a lambda that
    // closes the pad (restores the preview) and returns true when
    // it did; the X override + the Back callback call it first.
    // Cleared in dismissGenericOverlay so a stale action never
    // runs after the Sign screen is gone.
    private var signPadBackAction: (() -> Boolean)? = null
    // v0.1.258 (user 2026-12-04 08:19 IST: Organize PDF result
    // screen redesign — 3 results: Original, Compressed, Small):
    // the 3 result files on the Organize results screen.
    // dismissGenericOverlay moves any UNSAVED variant to Cache
    // (same global rule as genericResultFile); the saved one
    // stays put — it lives in Files via MediaStore.
    private var organizeResultFiles: List<File> = emptyList()
    // v0.1.258: same for the Page Numbers 3-result screen.
    private var pageNumbersResultFiles: List<File> = emptyList()
    // v0.1.260 (audit M-P3): the Extract Images / PDF-to-JPG
    // result files (images in pdf/images_<ts>/ and pdf/jpg_<ts>/).
    // They were never assigned to any tracked list, so leaving
    // the tool stranded them. dismissGenericOverlay moves any
    // UNSAVED one to Cache (same global rule); a saved one is
    // recorded in publishedUris by the save loop and stays put.
    private var genericImageResultFiles: List<File> = emptyList()

    // Sign screen state (v0.1.153, Fix #23).
    private var signInput: File? = null
    @Volatile private var signPageIndex = 0
    private var signPageTotal = 0
    private var signPageW = 0f
    private var signPageH = 0f
    private var signPageBitmap: Bitmap? = null
    private var signSigColor = 0xFF111827.toInt()
    private var signArchive = false

    // Smart Compress overlay state (v0.1.149).
    private var smartOverlay: View? = null
    private var smartInput: File? = null
    private var smartOriginalSize = 0L
    private var smartLevelFiles = mutableListOf<File>()
    private var smartRows = mutableListOf<LinearLayout>()
    private var smartRowFiles = mutableListOf<File?>()
    private var smartSelected = -1
    private var smartCustomFile: File? = null
    // v0.1.354: saved name for the Custom result,
    // "originalname_target_10mb.pdf" (original first, never
    // starting with "target"). Set when the run starts.
    private var smartCustomSaveName: String? = null
    private var smartCustomUnitMb = false
    private var smartCustomDialog: Dialog? = null
    private var customResultBox: LinearLayout? = null
    private var tvCustomResultSize: TextView? = null
    private var tvSmartComputing: TextView? = null
    private var smartProgressBar: ProgressBar? = null
    private var smartProgressBox: LinearLayout? = null
    private var smartResultsBox: LinearLayout? = null
    private var tvSmartCustomResult: TextView? = null
    private var etSmartCustomKb: EditText? = null
    // Custom size popup rows (user 2026-12-07): the result state
    // shows ONLY View + Save, so the input row and the
    // Close + Compress row must be reachable from
    // runSmartCustomSize() when the result lands.
    private var smartCustomInputRow: LinearLayout? = null
    private var smartCustomUnitPills: List<TextView> = emptyList()
    private var smartCustomActionRow: LinearLayout? = null
    // v0.1.353 (approved v12 result popup): refs the result
    // state fills/hides — title row + circle X, hint, target
    // pill, original/result sizes, smaller %, ready line.
    private var smartCustomTitle: TextView? = null
    private var smartCustomCloseX: TextView? = null
    private var smartCustomHint: TextView? = null
    private var tvCustomTargetPill: TextView? = null
    private var tvCustomOriginalSize: TextView? = null
    private var tvCustomSmaller: TextView? = null
    private var tvCustomReadyLine: TextView? = null
    private var ivSmartPreview: ImageView? = null
    private var smartPreviewBitmap: Bitmap? = null
    // v0.1.351: Smart inline large-PDF info (no popup) + button
    // guard while levels compute.
    private var tvSmartPageInfo: TextView? = null
    private var tvSmartLargeInfo: TextView? = null
    private var smartBtnSave: MaterialButton? = null
    private var smartBtnCustom: MaterialButton? = null
    // v0.1.352: Done hidden while computing (Close full width);
    // Custom stays enabled and can replace the Smart run.
    private var smartBtnClose: MaterialButton? = null
    private var smartBtnDone: MaterialButton? = null
    private var tvSmartPercent: TextView? = null
    private var smartCardExtras: LinearLayout? = null
    private var smartThread: Thread? = null
    private var smartCustomRunning = false
    private var smartLevelMeta = mutableListOf<Triple<Int, Float, Long>>()
    private var smartRunning = false
    private var smartCancelledRef: AtomicBoolean? = null
    private var smartLatestPage = 0
    private var smartLatestTotalPages = 0
    private var smartLatestPercent = 0
    private var smartShowLargeInfo = false
    private var smartLargeInfoRunnable: Runnable? = null

    // View (open PDF in the default viewer) publishes the cache
    // file to Documents/Femilaa once via MediaStore and reuses
    // that URI — so View + Save never create duplicate copies.
    private val publishedUris = mutableMapOf<File, Uri>()
    // v0.1.356 (H2): content stamp (length:lastModified) per
    // published file — the same PATH reused with new content
    // (re-merge saved under the same name) must publish the
    // NEW bytes, not return the previous file's URI.
    private val publishedStamps = mutableMapOf<File, String>()

    // Lossless Compress center result card state (v0.1.150).
    private var losslessOverlay: View? = null
    private var losslessResultFile: File? = null
    private var losslessPreviewBitmap: Bitmap? = null

    // Merge PDF overlay state (v0.1.150): drag-reorder list,
    // then a 3-size result page with rename.
    private var mergeOverlay: View? = null
    private var mergeFiles = mutableListOf<File>()
    private var mergeThumbCache = mutableMapOf<File, Bitmap>()
    private var mergePreviewBitmap: Bitmap? = null
    private var mergeAdapter: MergeAdapter? = null
    private var mergeTouchHelper: ItemTouchHelper? = null
    private var mergeResultFiles = mutableListOf<File>()
    private var mergeResultRows = mutableListOf<LinearLayout>()
    private var mergeResultSelected = -1
    private var etMergeName: EditText? = null
    // v0.1.351: Merge loading/progress/cancel state.
    private var mergeBtn: MaterialButton? = null
    private var mergeHintText: TextView? = null
    private var mergeProgressBox: LinearLayout? = null
    private var mergeProgressBar: ProgressBar? = null
    private var mergeProgressText: TextView? = null
    private var mergeCancelBtn: TextView? = null
    private var mergeRunning = false
    private var mergeCancelledRef: AtomicBoolean? = null
    private var mergeLoadCancelled = AtomicBoolean(false)
    private var mergeThumbExecutor: java.util.concurrent.ExecutorService? = null

    // Split PDF overlay state (v0.1.150).
    private var splitOverlay: View? = null
    private var splitInput: File? = null
    private var splitPageCount = 0
    private var splitOption = 0 // 0 range, 1 every N, 2 single pages
    // v0.1.152, Fix #13: first-page preview at the top of Split.
    private var ivSplitPreview: ImageView? = null
    private var splitPreviewBitmap: Bitmap? = null
    private var etSplitRange: EditText? = null
    private var etSplitEvery: EditText? = null
    private var etSplitSingle: EditText? = null
    // v0.1.358 (M1): Split button becomes Cancel while running.
    private var btnSplitRef: MaterialButton? = null
    private var splitRunning = false
    private var splitResultFiles = mutableListOf<File>()
    // v0.1.193: tap-to-select on the Split results (indices into
    // splitResultFiles) — "Save Selected" saves only these.
    private var splitResultSelected = mutableSetOf<Int>()

    // (P-H3, 2026-12-06): background PDF jobs are cancellable by
    // generation — leaving a tool bumps the generation, and every
    // job checks its captured generation before posting any
    // result, so an abandoned job can never resurrect a result
    // screen over the menu the user returned to. Dismiss paths +
    // onDestroy bump it; each job captures its generation on the
    // UI thread BEFORE its thread starts.
    private var pdfJobSeq = 0
    private fun startPdfJob(): Int { pdfJobSeq += 1; return pdfJobSeq }
    private fun cancelPdfJobs() { pdfJobSeq += 1 }
    private fun jobAlive(job: Int): Boolean = job == pdfJobSeq

    // v0.1.356 (H7): Organize / Page Numbers variant files are
    // built on a background thread while their result screen is
    // already open. They used to be tracked only in the final
    // UI callback, so leaving before both variants were ready
    // stranded the original + any finished variant in pdf/ and
    // the thread kept compressing for a screen that was gone.
    // Now the original is tracked the moment the result screen
    // opens and each finished variant is registered the moment
    // it completes. The lock makes check-and-register atomic
    // against the dismiss/destroy snapshot: a variant either
    // lands in the tracked list before the snapshot (dismiss
    // moves it to Cache) or sees its job cancelled and the
    // caller moves it to Cache itself — never neither, never
    // both. Returns false when the job is already cancelled.
    private val variantResultLock = Any()
    private fun registerVariantResult(
        job: Int, file: File, organize: Boolean
    ): Boolean {
        synchronized(variantResultLock) {
            if (!jobAlive(job)) return false
            if (organize) {
                if (!organizeResultFiles.contains(file)) {
                    organizeResultFiles = organizeResultFiles + file
                }
            } else {
                if (!pageNumbersResultFiles.contains(file)) {
                    pageNumbersResultFiles =
                        pageNumbersResultFiles + file
                }
            }
            return true
        }
    }

    /** Snapshot + clear the variant lists under the lock (H7);
     *  the caller moves the snapshot to Cache outside the lock.
     *  Dismiss/destroy bump the job generation BEFORE this, so
     *  a variant finishing afterwards cannot register into the
     *  cleared lists — it self-moves to Cache instead. */
    private fun takeVariantResults(): Pair<List<File>, List<File>> {
        synchronized(variantResultLock) {
            val taken = organizeResultFiles to pageNumbersResultFiles
            organizeResultFiles = emptyList()
            pageNumbersResultFiles = emptyList()
            return taken
        }
    }

    // v0.1.353 (big-PDF lag fix): thumbnail sessions open for
    // the current generic-overlay screen (Organize / Delete /
    // Rotate / Sign). dismissGenericOverlay closes them all —
    // including when a result screen replaces the tool screen
    // via newToolOverlay — so a parsed 39 MB document never
    // outlives its screen.
    private val thumbSessions = mutableListOf<PdfTools.ThumbSession>()
    private fun registerThumbSession(): PdfTools.ThumbSession {
        val session = PdfTools.ThumbSession()
        thumbSessions.add(session)
        return session
    }
    private fun closeThumbSessions() {
        for (session in thumbSessions) {
            try { session.close() } catch (_: Throwable) { }
        }
        thumbSessions.clear()
    }

    /** v0.1.353 (big-PDF lag fix): ONE worker thread rendering
     *  queued thumbnails, visible-first. The old code spawned a
     *  thread per grid cell and every thread fully re-parsed
     *  the PDF — scrolling a 390-page grid queued hundreds of
     *  parses and froze the app. Now: binds enqueue, the single
     *  worker picks the first still-wanted item (priority items
     *  first — Sign's current page), stale items (scrolled away
     *  / page left) are dropped via [onDrop] so their loading
     *  flag clears and a later bind re-queues them, and renders
     *  go through a ThumbSession (one parse total). */
    private inner class ThumbQueue<T>(
        private val isWanted: (T) -> Boolean,
        private val isPriority: (T) -> Boolean = { false },
        private val render: (T) -> Bitmap?,
        private val onDrop: (T) -> Unit,
        private val deliver: (T, Bitmap?) -> Unit
    ) {
        private val lock = Object()
        private val pending = ArrayDeque<T>()
        private var running = false
        private var stopped = false

        fun enqueue(item: T) {
            synchronized(lock) {
                if (stopped || pending.contains(item)) return
                pending.addLast(item)
                if (!running) {
                    running = true
                    Thread { loop() }.start()
                }
            }
        }

        fun stop() {
            synchronized(lock) {
                stopped = true
                pending.clear()
            }
        }

        private fun loop() {
            while (true) {
                var picked: T? = null
                val drops = mutableListOf<T>()
                synchronized(lock) {
                    if (stopped) {
                        running = false
                        return
                    }
                    // Priority + wanted first, then first wanted;
                    // unwanted items met on the way are dropped.
                    var firstWanted: T? = null
                    val it = pending.iterator()
                    while (it.hasNext()) {
                        val cand = it.next()
                        if (!isWanted(cand)) {
                            drops.add(cand); it.remove()
                        } else if (isPriority(cand)) {
                            picked = cand; it.remove(); break
                        } else if (firstWanted == null) {
                            firstWanted = cand
                        }
                    }
                    if (picked == null && firstWanted != null) {
                        picked = firstWanted
                        pending.remove(firstWanted)
                    }
                    if (picked == null) running = false
                }
                for (d in drops) {
                    try { onDrop(d) } catch (_: Throwable) { }
                }
                val item = picked ?: return
                val bmp = try { render(item) } catch (_: Throwable) { null }
                try { deliver(item, bmp) } catch (_: Throwable) {
                    try { bmp?.recycle() } catch (_: Throwable) { }
                }
            }
        }
    }
    // (P-M15): double-tap guards for saves that had none.
    private var savingMerge = false
    private var savingSplit = false
    private var savingSmart = false
    // (P-M3): same guard for the Smart Custom save — it had none.
    private var savingSmartCustom = false
    // (L-8): pick generation — bumped on every pickPdfThen /
    // pickPdfsThen call, so a pick callback landing after the user
    // started a newer pick (or left) never opens a stale tool
    // screen. Separate from pdfJobSeq: a pick starts no job, so
    // pdfJobSeq would not invalidate it.
    private var pdfPickSeq = 0
    // (P-M6a): inputs of the tool screen currently open, so the
    // dismiss path can unmark them in-use — picked files used to
    // stay marked until the activity died, blocking cache expiry
    // for the activity's whole lifetime.
    private val activeToolInputs = mutableListOf<File>()
    private fun trackToolInput(file: File) {
        if (!activeToolInputs.contains(file)) activeToolInputs.add(file)
    }
    private fun releaseToolInputs() {
        for (f in activeToolInputs) {
            try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
            pickedInputs.remove(f)
        }
        activeToolInputs.clear()
    }
    // (P-M1): the tool screen currently open + its picked input,
    // so a rotation can reopen the same tool on the same file.
    // Placed signatures, selections, reorder state and job
    // progress are NOT restored — only the tool + input.
    private var currentToolKey: String? = null
    private var currentToolInput: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_tools)

        // Status bar (v0.1.97): keep it visible, no overlap.
        // Must be called AFTER setContentView (v0.1.133).
        StatusBar.setup(this, true)
        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).apply {
            // Dark Mode: header bg/title already @color/femilaa_*
            // (values-night aware); the back-arrow drawable tint
            // is hardcoded dark, so re-tint it for Dark.
            setBackgroundColor(getColor(R.color.femilaa_surface))
            setTitleTextColor(getColor(R.color.femilaa_text))
            navigationIcon?.mutate()?.setTint(AppTheme.tint(0xFF111827.toInt()))
            setNavigationOnClickListener { finish() }
        }

        buildMenu()

        // (P-M1): rotation restore — reopen the tool screen that
        // was open, on the same picked file, if it still exists.
        if (savedInstanceState != null) {
            val restoreKey = savedInstanceState.getString("pdf_tool")
            val restorePath = savedInstanceState.getString("pdf_input")
            // (P-M5): Merge restores its whole file list, in
            // order — the single-input path below cannot carry it.
            if (restoreKey == "merge") {
                val mergePaths = savedInstanceState.getStringArrayList("pdf_merge_files")
                val mergeRestore = mergePaths
                    ?.map { File(it) }
                    ?.filter { it.exists() && it.length() > 0L }
                    ?: emptyList()
                if (mergeRestore.isNotEmpty()) {
                    for (f in mergeRestore) {
                        try { CacheManager.markInUse(f) } catch (_: Throwable) { }
                        if (!pickedInputs.contains(f)) pickedInputs.add(f)
                    }
                    reopenTool("merge", mergeRestore[0], mergeRestore)
                }
            } else if (restoreKey != null && restorePath != null) {
                val restoreFile = File(restorePath)
                if (restoreFile.exists() && restoreFile.length() > 0L) {
                    try { CacheManager.markInUse(restoreFile) } catch (_: Throwable) { }
                    if (!pickedInputs.contains(restoreFile)) pickedInputs.add(restoreFile)
                    reopenTool(restoreKey, restoreFile)
                }
            }
        }

        // Direct open from Main UI Quick pick / Favorites / search
        // (navigation routing only): show the SAME intro popup the
        // menu card opens first (icon + bullets + Back / Pick PDF)
        // — never the picker directly (user 2026-12-14). Back from
        // the intro finishes this activity, returning to Main;
        // Pick runs the tool's normal entry. Without the intro
        // flag the tool entry runs straight away, as before.
        // Skipped on rotation restore (saved state above already
        // reopened the tool that was open).
        if (savedInstanceState == null) {
            val openId = intent.getStringExtra(EXTRA_OPEN_TOOL)
            val introTool = if (
                intent.getBooleanExtra(EXTRA_SHOW_INTRO, false)
            ) {
                val introName = mapOf(
                    "compress_pdf" to "Smart Compress",
                    "pdf_lossless" to "Lossless Compress",
                    "merge_pdf" to "Merge PDF",
                    "split_pdf" to "Split PDF",
                    "organize_pdf" to "Organize PDF",
                    "sign_pdf" to "Sign PDF",
                    "page_numbers" to "Page Numbers",
                    "protect_unlock" to "Protect / Unlock",
                    "repair_pdf" to "Repair PDF",
                    "pdf_to_jpg" to "PDF to JPG",
                    "rotate_pdf" to "Rotate PDF",
                    "image_to_pdf" to "Image to PDF",
                    "delete_pages" to "Delete Pages",
                    "watermark_pdf" to "Watermark",
                    "extract_images" to "Extract Images",
                    "resize_pages" to "Resize Pages"
                )[openId]
                menuTools.firstOrNull { it.name == introName }
            } else null
            if (introTool != null) {
                showToolPopup(introTool, finishOnBack = true)
            } else when (openId) {
                "compress_pdf" -> compressSmartPdf()
                "pdf_lossless" -> compressPdf()
                "merge_pdf" -> mergePdfs()
                "split_pdf" -> splitPdf()
                "organize_pdf" -> organizePdf()
                "sign_pdf" -> signPdf()
                "page_numbers" -> pageNumbersPdf()
                "protect_unlock" -> protectUnlockPdf()
                "repair_pdf" -> repairPdf()
                "pdf_to_jpg" -> pdfToJpg()
                "rotate_pdf" -> rotatePdf()
                "image_to_pdf" -> startActivity(
                    Intent(this, ImageToPdfActivity::class.java).apply {
                        putExtra("blueTheme", true)
                    }
                )
                "delete_pages" -> deletePagesPdf()
                "watermark_pdf" -> watermarkPdf()
                "extract_images" -> extractImagesPdf()
                "resize_pages" -> resizePdf()
            }
        }

        // System Back inside a PDF tool asks "Leave?" first
        // (v0.1.155, Fix #41 — Image Tools style), instead of
        // dropping straight back to the menu.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // v0.1.258: if the Sign PDF draw pad is open, Back
                // just closes the pad (back to the preview) — it
                // must NOT exit the tool. closeSignPad returns
                // true only when it actually closed the pad.
                if (signPadBackAction?.invoke() == true) return
                if (genericOverlay != null || smartOverlay != null ||
                    losslessOverlay != null || mergeOverlay != null ||
                    splitOverlay != null
                ) {
                    attemptLeavePdf { dismissTopPdfOverlay() }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Status-bar height in px (v0.1.151, Fix #7): the tool overlays
     * are added to android.R.id.content, ABOVE the activity's
     * fitsSystemWindows insets, so each overlay root must add this
     * top padding itself — otherwise the header overlaps the bar. */
    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    // Contrast (audit): white text on PDF blue #1E88E5 is 3.68:1
    // in Light (Dark #71A4F4: 2.52:1) — below 4.5:1 for pill
    // text. Filled pills use a minimally darkened same-hue blue
    // (white on it: 4.57:1 Light / 4.59:1 Dark); unselected pill
    // text uses it in Light (on white, 4.57:1) and keeps bright
    // #71A4F4 in Dark (on the dark surface, 6.79:1).
    private fun pdfPillFilledColor(): Int = AppTheme.pick(
        Color.parseColor("#1B78CB"), Color.parseColor("#5276B0")
    )

    private fun pdfPillTextColor(): Int = AppTheme.pick(
        Color.parseColor("#1B78CB"), getColor(R.color.femilaa_blue)
    )

    /** Plain TextView pill button for Dialogs (v0.1.151, Fix #1):
     * the proven pattern from the WebP View button — a plain
     * TextView + GradientDrawable, never a MaterialButton (whose
     * text clipped to nothing in the v0.1.150 tool popup). The
     * caller sets the LayoutParams (row pill or full width). */
    private fun popupPillButton(text: String, filled: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                if (filled) {
                    setColor(pdfPillFilledColor())
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), pdfPillTextColor())
                }
            }
            setTextColor(if (filled) Color.WHITE else pdfPillTextColor())
            setOnClickListener { onClick() }
        }
    }

    /** Rounded white input box (v0.1.151): EditTexts with a bordered
     * box look professional; the bare underline looks unfinished. */
    private fun inputBoxBackground(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(AppTheme.bg(Color.WHITE))
            setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
        }
    }
    // ------------------------------------------------------------------
    // Generic full-screen tool overlay (v0.1.153, priority #1).
    // Every tool screen is built on newToolOverlay(): a full-screen
    // root above the menu (status-bar padding, consumes ALL touches
    // so nothing falls through to the menu behind), a header with
    // X + title, and a dismiss that recycles the screen's bitmaps.
    // ------------------------------------------------------------------

    private fun newToolOverlay(title: String): LinearLayout {
        dismissGenericOverlay()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_surface))
            setPadding(dp(16), statusBarHeightPx() + dp(16), dp(16), dp(16))
            // 2026-12-07: bottom bar above the nav bar
            // (3-button nav is tall — see StatusBar doc).
            StatusBar.applyNavigationBarBottomPadding(this, dp(16))
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissGenericOverlay() } }
        }
        val titleView = TextView(this).apply {
            text = title
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(titleView)
        root.addView(header)
        findViewById<ViewGroup>(android.R.id.content).addView(root)
        genericOverlay = root
        // v0.1.257: a fresh overlay has no result yet — clear any
        // stale genericResultFile so dismissGenericOverlay never
        // moves a previous tool's file again. showPdfResultScreen
        // sets it to its own outFile right after this call.
        genericResultFile = null
        // v0.1.258: same for the Organize / Page Numbers
        // 3-result files. (H7): under the variant lock, after
        // dismissGenericOverlay above already snapshotted and
        // moved any tracked variant — this only clears stale
        // state, it never discards a live variant.
        synchronized(variantResultLock) {
            organizeResultFiles = emptyList()
            pageNumbersResultFiles = emptyList()
        }
        // v0.1.260 (audit M-P3): same for the Extract Images /
        // PDF-to-JPG result files.
        genericImageResultFiles = emptyList()
        return root
    }

    private fun dismissGenericOverlay() {
        // v0.1.198 Fix 3a: Protect/Unlock sets FLAG_SECURE — clear
        // it on EVERY exit (this is the single shared exit path).
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Protect/Unlock sets ADJUST_RESIZE for its password
        // field; every other screen keeps the default.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED)
        // (P-H3): leaving this screen cancels any job still
        // running for it, so it can never post a result screen
        // afterwards. (P-M6a): the screen's picked inputs stop
        // being in-use. (P-M1): no tool is open any more.
        cancelPdfJobs()
        // v0.1.353: release parsed thumbnail documents with
        // the screen (also when newToolOverlay replaces it).
        closeThumbSessions()
        releaseToolInputs()
        currentToolKey = null
        currentToolInput = null
        val overlay = genericOverlay ?: return
        try {
            findViewById<ViewGroup>(android.R.id.content).removeView(overlay)
        } catch (_: Throwable) { }
        genericOverlay = null
        // v0.1.258: the Sign screen is gone — clear its pad-back
        // action so a stale lambda never runs afterwards.
        signPadBackAction = null
        // v0.1.257 (global unsaved -> Cache rule): if the result
        // on this screen was NOT saved (not in publishedUris),
        // move it to Cache instead of stranding it in the pdf/
        // subdir where nothing lists it. A saved file stays put
        // — it lives in Files via MediaStore.
        var cacheMoveFailed = false
        genericResultFile?.let { f ->
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) cacheMoveFailed = true
            }
        }
        genericResultFile = null
        // v0.1.258 (Organize 3-result redesign): move any UNSAVED
        // Organize variant to Cache too (same global rule). The
        // saved variant is in publishedUris, so it stays put.
        // Empty for every other tool — no-op there.
        // (H7): snapshot under the lock — includes the original
        // (tracked since the result screen opened) and every
        // variant finished so far, even when leaving before the
        // rows were ready. A variant still compressing is
        // cancelled via isCancelled and deletes its own partial
        // output; one finishing after this snapshot self-moves.
        val (organizeTaken, pageNumbersTaken) = takeVariantResults()
        for (f in organizeTaken) {
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) cacheMoveFailed = true
            }
        }
        // v0.1.258 (Page Numbers 3-result redesign): same for
        // any UNSAVED numbered variant. Empty for every other
        // tool — no-op there.
        for (f in pageNumbersTaken) {
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) cacheMoveFailed = true
            }
        }
        // v0.1.260 (audit M-P3): same for any UNSAVED Extract
        // Images / PDF-to-JPG result. Empty for every other
        // tool — no-op there.
        for (f in genericImageResultFiles) {
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) cacheMoveFailed = true
            }
        }
        genericImageResultFiles = emptyList()
        // (P-M7): one short toast only when a move actually
        // failed — success behaviour is unchanged.
        if (cacheMoveFailed) toast("Couldn't move an unsaved file to Cache")
        for (bmp in genericOverlayBitmaps) {
            try { bmp.recycle() } catch (_: Throwable) { }
        }
        genericOverlayBitmaps = mutableListOf()
        signInput = null
        signPageBitmap = null
    }

    /** v0.1.353: sampled thumbnail decode for Extract/JPG
     *  grids (same sampling as before) — called only for
     *  visible cells via ThumbQueue, never for all 390. */
    private fun decodeSampledThumb(file: File): Bitmap? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
            val smaller = minOf(bounds.outWidth, bounds.outHeight)
            if (smaller <= 0) return null
            val sample = (smaller / 240).coerceAtLeast(1)
            val opts = android.graphics.BitmapFactory.Options()
                .apply { inSampleSize = sample }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /** Dismiss whichever PDF tool overlay is open (same priority
     * as the old Back handler). Used by the leave dialog. */
    private fun dismissTopPdfOverlay() {
        when {
            genericOverlay != null -> dismissGenericOverlay()
            smartOverlay != null -> dismissSmartOverlay()
            losslessOverlay != null -> dismissLosslessOverlay()
            mergeOverlay != null -> dismissMergeOverlay()
            splitOverlay != null -> dismissSplitOverlay()
        }
    }

    /** Leave confirmation (v0.1.155, Fix #41): the SAME
     * "Leave this tool?" dialog Image Tools shows (attemptLeave)
     * — "!" in a teal circle, "Your work will be discarded.",
     * Cancel (outline) / Leave (filled teal). Shown when system
     * Back OR a tool screen's X / Back / Close is pressed inside
     * ANY PDF tool screen. Cancel stays in the tool; Leave runs
     * [onLeave] (dismisses the tool back to the menu). Done
     * buttons and save-success paths do NOT ask — that work is
     * finished. Buttons are the PDF-proven plain TextView pills
     * (v0.1.151), never MaterialButtons. */
    private fun attemptLeavePdf(onLeave: () -> Unit) {
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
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
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(20), dp(20), dp(20), dp(20))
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
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_blue))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        val title = TextView(this).apply {
            text = "Leave this tool?"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) }
        }
        headerRow.addView(icon)
        headerRow.addView(title)
        val message = TextView(this).apply {
            // v0.1.260 (audit L-P3): the work is NOT discarded —
            // unsaved results are moved to Cache.
            text = "Your unsaved work will be moved to Cache."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, dp(12), 0, 0)
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        val btnCancel = popupPillButton("Cancel", false) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnLeave = popupPillButton("Leave", true) {
            dialog.dismiss()
            onLeave()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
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

    /** File info line under the header ("name • 12 pages • 2.3 MB"). */
    private fun toolFileLine(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
    }

    /** Standard 170dp first-page preview box. */
    private fun toolPreviewBox(): ImageView {
        return ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(12) }
        }
    }

    /** Render the first page off the UI thread into [iv]. */
    private fun loadToolPreview(iv: ImageView, file: File, width: Int = 480) {
        // (L-3): capture the overlay instance at load start — the
        // old check (genericOverlay != null) let a thumb rendered
        // for a departed screen attach to whatever screen is open
        // now (e.g. a result screen's preview).
        val overlayAtStart = genericOverlay
        Thread {
            try {
                val thumb = PdfTools.renderFirstPageThumb(file, width)
                safeUi {
                    if (thumb != null && genericOverlay != null && genericOverlay === overlayAtStart) {
                        genericOverlayBitmaps.add(thumb)
                        iv.setImageBitmap(thumb)
                    } else if (thumb != null) {
                        // v0.1.260 (audit L-P7): the overlay is
                        // gone — recycle the bitmap instead of
                        // dropping it unrecycled.
                        try { thumb.recycle() } catch (_: Throwable) { }
                    }
                }
            } catch (_: Throwable) { }
        }.start()
    }

    /** Bold section label ("Position", "Format", ...). */
    private fun toolSectionLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(8)
            }
        }
    }

    /** One row of option chips (equal width, 8dp gaps). */
    private fun toolChipRow(chips: List<TextView>): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            for ((i, chip) in chips.withIndex()) {
                chip.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = dp(8)
                }
                addView(chip)
            }
        }
    }

    /** Back (outline) + primary action (teal filled) bottom row. */
    private fun toolBottomRow(actionLabel: String, onAction: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val btnBack = popupPillButton("Back", false) { attemptLeavePdf { dismissGenericOverlay() } }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnAction = popupPillButton(actionLabel, true) { onAction() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        row.addView(btnBack)
        row.addView(btnAction)
        return row
    }

    /** Short grey explanation line under the preview. */
    private fun toolExplain(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
    }

    /** Result/status line inside a tool screen (grey, centred). */
    private fun toolStatusLine(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
    }


    // v0.1.270 (C5): picked PDFs registered in-use in
    // copyUriToCacheNamed (the single funnel for all picks).
    // cleanExpired must not delete a tool's input while the user
    // is still working on it — a picked PDF's lastModified never
    // changes while a job runs, so it ages past the duration.
    private val pickedInputs = mutableListOf<File>()

    override fun onDestroy() {
        // (P-H3): no job may post to a destroyed activity.
        cancelPdfJobs()
        closeThumbSessions()
        // (P-M1): a rotation destroys the activity without any
        // dismiss — unsaved results still go to Cache.
        moveAllUnsavedResultsToCache()
        // v0.1.270 (C5): drop the in-use registrations — the
        // activity is going away, so the picked PDFs are no longer
        // live job inputs and normal cache expiry applies again.
        for (f in pickedInputs) {
            try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
        }
        pickedInputs.clear()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // (P-M1): only the tool + its picked input survive a
        // rotation; everything inside the screen is rebuilt.
        val key = currentToolKey
        val input = currentToolInput
        if (key != null && input != null && input.exists()) {
            outState.putString("pdf_tool", key)
            outState.putString("pdf_input", input.absolutePath)
        }
        // (P-M5): Merge's file list (+ order) — the single input
        // above only carries the first file.
        if (key == "merge" && mergeFiles.isNotEmpty()) {
            outState.putStringArrayList(
                "pdf_merge_files",
                ArrayList(mergeFiles.map { it.absolutePath })
            )
        }
    }

    /** (P-M1) Reopen a tool screen on an already-picked file —
     *  the same pageInfo -> show*Screen flow the pick callbacks
     *  run, minus the picker. A file that will not open toasts
     *  instead of opening a broken screen. */
    private fun reopenTool(key: String, input: File, mergeInputs: List<File>? = null) {
        // (L-8): reopen runs on worker threads — capture the job
        // generation now; a thread that lands after the user left
        // (dismiss/onDestroy bumps it) must not open a tool screen
        // over the menu.
        val reopenGen = pdfJobSeq
        when (key) {
            // (P-M5): restore the Merge list in its saved order.
            // mergeInputs is only set by the onCreate restore path.
            "merge" -> {
                val files = (mergeInputs ?: listOf(input))
                    .filter { it.exists() && it.length() > 0L }
                if (files.isNotEmpty()) showMergeList(files)
            }
            "lossless" -> showLosslessScreen(input)
            "smart" -> showSmartResults(input)
            "protect" -> Thread {
                // C-1: locked-first, exactly like protectUnlockPdf.
                val locked = PdfTools.isLocked(input)
                val info = if (locked) null else PdfTools.pageInfo(input, 0)
                safeUi {
                    if (!jobAlive(reopenGen)) return@safeUi
                    if (locked) showProtectUnlockScreen(input, 0, locked = true)
                    else if (info == null) toast("Could not open this PDF")
                    else showProtectUnlockScreen(input, info.first)
                }
            }.start()
            "repair" -> Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (!jobAlive(reopenGen)) return@safeUi
                    showRepairScreen(input, info?.first ?: 0)
                }
            }.start()
            else -> Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (!jobAlive(reopenGen)) return@safeUi
                    if (info == null) {
                        toast("Could not open this PDF")
                    } else when (key) {
                        "split" -> showSplitOptions(input, info.first)
                        "rotate" -> showRotateScreen(input, info.first)
                        "watermark" -> showWatermarkScreen(input, info.first)
                        "pagenumbers" -> showPageNumbersScreen(input, info.first, info.second, info.third)
                        "extract" -> showExtractImagesScreen(input, info.first)
                        "jpg" -> showPdfToJpgScreen(input, info.first)
                        "organize" -> showOrganizeScreen(input, info.first)
                        "delete" -> showDeletePagesScreen(input, info.first)
                        "resize" -> showResizeScreen(input, info.first)
                        "sign" -> showSignScreen(input, info.first, info.second, info.third)
                    }
                }
            }.start()
        }
    }

    /** (P-M1): on activity destroy (rotation included), unsaved
     *  result files must still reach the Cache tab — the dismiss
     *  paths do this when the user leaves via Back/X, but a
     *  rotation destroys the activity without any dismiss. */
    private fun moveAllUnsavedResultsToCache() {
        // (P-M7): checked moves — failures are logged by the
        // helper; no toast here, the activity is being destroyed.
        genericResultFile?.let { f ->
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
        // (H7): same locked snapshot as dismiss — rotation
        // before the variants were ready still caches the
        // original + any finished variant.
        val (organizeTaken, pageNumbersTaken) = takeVariantResults()
        for (f in organizeTaken) {
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
        for (f in pageNumbersTaken) {
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
        for (f in genericImageResultFiles) {
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
        losslessResultFile?.let { f ->
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
        for (f in smartLevelFiles) {
            if (!publishedUris.containsKey(f)) {
                // Same never-bigger rule as dismissSmartOverlay:
                // a not-smaller level is deleted, never cached
                // (rotation must not smuggle it into Cache).
                if (smartOriginalSize > 0 && f.length() >= smartOriginalSize) {
                    try { f.delete() } catch (_: Throwable) { }
                } else moveUnsavedToCacheOrWarn(f)
            }
        }
        smartCustomFile?.let { f ->
            if (!publishedUris.containsKey(f)) {
                if (smartOriginalSize > 0 && f.length() >= smartOriginalSize) {
                    try { f.delete() } catch (_: Throwable) { }
                } else moveUnsavedToCacheOrWarn(f)
            }
        }
        for (f in mergeResultFiles) {
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
        for (f in splitResultFiles) {
            if (!publishedUris.containsKey(f)) moveUnsavedToCacheOrWarn(f)
        }
    }

    /** Copy a picked file to the cache KEEPING its original file
     * name (v0.1.151, Fix #7): the old "single.pdf" / "merge_N.pdf"
     * names hid the real file name from every screen. Names are
     * made unique when two picked files share one. */
    // (P-M16): returns null when the copy produced no usable
    // file — FileUtils.copyUriToCache returns the File even when
    // the source could not be read (phantom file), and returns
    // null outright in the new version. Callers must null-check.
    private fun copyUriToCacheNamed(uri: Uri): File? {
        var name = FileUtils.fileName(contentResolver, uri)
            .replace("/", "_").replace("\\", "_")
        if (name.isBlank()) name = "file.pdf"
        val base = name.substringBeforeLast(".", name)
        val ext = name.substringAfterLast(".", "")
        var candidate = name
        var n = 2
        while (File(cacheDir, candidate).exists()) {
            candidate = if (ext.isEmpty() || ext == name) "${base}_$n" else "${base}_$n.$ext"
            n++
        }
        val file: File? = FileUtils.copyUriToCache(this, uri, candidate)
        val f = file ?: return null
        // A 0-byte copy is a phantom too — never hand it to pageInfo.
        if (!f.exists() || f.length() == 0L) return null
        // v0.1.270 (C5): register the picked PDF in-use (see the
        // field above). Only a file that actually exists is
        // registered — a phantom path must not linger in the
        // registry.
        CacheManager.markInUse(f)
        pickedInputs.add(f)
        return f
    }


    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------
    // Menu (v0.1.149): top 4 featured 2x2, then 12 tools 3-per-row in
    // the user's exact order. Weight-shared rows = single screen,
    // no ScrollView, fits any phone. v0.1.149 fixes: featured rows
    // taller (weight 1.25) so subtitles are never clipped, grid
    // cards stronger contrast (#E9ECEF + border) with 14sp bold
    // labels so every box is CLEAR.
    // ------------------------------------------------------------------

    private data class Tool(
        val name: String,
        val subtitle: String?,
        val kind: PdfIconView.Kind,
        val featured: Boolean,
        val explain: String,
        val pickLabel: String = "Pick PDF",
        // v0.1.155, Fix #40: a shorter label for the grid card only
        // (the popup title and screen title keep [name]). It must
        // sit BEFORE [action]: the trailing lambda binds to the
        // last parameter, so a field after [action] would swallow it.
        val gridName: String? = null,
        val action: () -> Unit
    )

    /** Every menu tool, kept so direct routing can show the
     *  tapped tool's existing intro popup (Favorites / Quick
     *  pick / search) without duplicating its definition. */
    private var menuTools: List<Tool> = emptyList()

    private fun buildMenu() {
        val area = findViewById<LinearLayout>(R.id.contentArea)
        val featured = listOf(
            listOf(
                Tool("Smart Compress", "Best size", PdfIconView.Kind.SMART, true,
                    "• 5 quality levels — pick the best size\n• Custom target size (e.g. 100 KB)\n• Smaller file, same look") { compressSmartPdf() },
                Tool("Lossless Compress", "No quality loss", PdfIconView.Kind.LOSSLESS, true,
                    "• Smaller file, zero quality loss\n• No image is re-compressed\n• Every pixel stays exactly the same") { compressPdf() }
            ),
            listOf(
                Tool("Merge PDF", "Combine into one", PdfIconView.Kind.MERGE, true,
                    "• Combine many PDFs into one\n• Drag files into any order\n• Top file comes first") { mergePdfs() },
                Tool("Split PDF", "Split into pages", PdfIconView.Kind.SPLIT, true,
                    "• Cut one PDF into smaller PDFs\n• By page range, every N pages, or single pages") { splitPdf() }
            )
        )
        // v0.1.153: grid order — Fix #27 swaps PDF to JPG and Page
        // Numbers; Fix #26 puts Delete Pages in the old Extract
        // Text slot (row 3, third card). Extract Text is REMOVED
        // (Fix #25) — no replacement was invented for it.
        val grid = listOf(
            listOf(
                Tool("Organize PDF", null, PdfIconView.Kind.ORGANIZE, false,
                    "• Reorder pages with real previews\n• Drag, delete, duplicate, rotate") { organizePdf() },
                Tool("Sign PDF", null, PdfIconView.Kind.SIGN, false,
                    "• See your PDF page first\n• Draw your signature, place it anywhere") { signPdf() },
                Tool("Page Numbers", null, PdfIconView.Kind.PAGE_NO, false,
                    "• Add page numbers to every page\n• Position, format, size and colour") { pageNumbersPdf() }
            ),
            listOf(
                Tool("Protect / Unlock", null, PdfIconView.Kind.LOCK, false,
                    "• Lock your PDF with a password\n• Unlock one when you know the password",
                    gridName = "Lock / Unlock") { protectUnlockPdf() },
                Tool("Repair PDF", null, PdfIconView.Kind.REPAIR, false,
                    "• Fix a PDF that won't open\n• Rebuilds the broken file structure") { repairPdf() },
                Tool("PDF to JPG", null, PdfIconView.Kind.JPG, false,
                    "• Turn every page into a JPG image\n• Each page saved as its own photo") { pdfToJpg() }
            ),
            listOf(
                Tool("Rotate PDF", null, PdfIconView.Kind.ROTATE, false,
                    "• Rotate all pages 90°, 180° or 270°\n• Content stays exactly the same") { rotatePdf() },
                Tool("Image to PDF", null, PdfIconView.Kind.IMG_PDF, false,
                    "• Turn your photos into a PDF\n• Pick the ones you want, reorder them", "Pick Images") {
                    // v0.1.176: blue theme — Image to PDF follows the PDF
                    // menu theme when opened from here.
                    startActivity(Intent(this, ImageToPdfActivity::class.java).apply {
                        putExtra("blueTheme", true)
                    })
                },
                Tool("Delete Pages", null, PdfIconView.Kind.DELETE_PAGES, false,
                    "• Delete pages you don't need\n• Tap pages to select, then delete") { deletePagesPdf() }
            ),
            listOf(
                Tool("Watermark", null, PdfIconView.Kind.WATERMARK, false,
                    "• Stamp your own text on every page\n• E.g. CONFIDENTIAL") { watermarkPdf() },
                Tool("Extract Images", null, PdfIconView.Kind.IMG_EXTRACT, false,
                    "• Save every photo inside your PDF\n• Each image saved on its own") { extractImagesPdf() },
                Tool("Resize Pages", null, PdfIconView.Kind.RESIZE, false,
                    "• Change every page to a new size\n• A4, Letter, A3, A5, Legal and more") { resizePdf() }
            )
        )
        menuTools = (featured + grid).flatten()
        for (row in featured) area.addView(buildRow(row, 1.25f))
        for (row in grid) area.addView(buildRow(row, 1f))
    }


    private fun buildRow(tools: List<Tool>, weight: Float): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, weight
            )
        }
        for (tool in tools) row.addView(buildCard(tool))
        return row
    }

    private fun buildCard(tool: Tool): LinearLayout {
        val density = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            // Ripple: resolve the attribute id via the theme
            // (android.R.attr.* are attribute ids, never drawables).
            val outValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            foreground = getDrawable(outValue.resourceId)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                if (tool.featured) {
                    // v0.1.174: PDF <-> Image UI colours interchanged
                    // (user 2026-11-24) — PDF takes Image's blue.
                    // Icons untouched.
                    setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                    setStroke((2 * density).toInt(), AppTheme.border(Color.parseColor("#1E88E5")))
                } else {
                    // v0.1.152, Fix #11: grid cards get the same
                    // excellent outline as the featured cards —
                    // clean white + 2dp blue border, professional.
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke((2 * density).toInt(), AppTheme.border(Color.parseColor("#1E88E5")))
                }
            }
            val params = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
            )
            val m = dp(6)
            params.setMargins(m, m, m, m)
            layoutParams = params
            setPadding(dp(6), dp(6), dp(6), dp(6))
            // v0.1.150: tapping a tool opens its intro popup first
            // (explanation + Pick PDF + Back) — never the file
            // picker directly.
            setOnClickListener { showToolPopup(tool) }
        }
        val iconSize = if (tool.featured) dp(52) else dp(40)
        val icon = PdfIconView(this).apply {
            kind = tool.kind
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        card.addView(icon)
        val name = AppCompatTextView(this).apply {
            text = tool.gridName ?: tool.name
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            // v0.1.155, Fix #40: the label must fit on ONE single
            // line, never clipped — auto-size shrinks it (14sp down
            // to 11sp) only when the card is too narrow, so it
            // stays 14sp on normal phones and never wraps or cuts.
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 11, 14, 1, TypedValue.COMPLEX_UNIT_SP
            )
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(name)
        if (tool.subtitle != null) {
            val sub = TextView(this).apply {
                text = tool.subtitle
                textSize = 12f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                gravity = Gravity.CENTER
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            }
            card.addView(sub)
        }
        return card
    }

    // ------------------------------------------------------------------
    // Tool intro popup (v0.1.150, ALL tools): tapping a tool opens
    // this popup FIRST — never the file picker directly. It explains
    // what the tool does, with a Pick button (opens the file
    // picker for that tool) and a Back button (back to the menu).
    // ------------------------------------------------------------------

    private fun showToolPopup(tool: Tool, finishOnBack: Boolean = false) {
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        // v0.1.153, Fix #21: the popup card used to stretch to the
        // screen edges (window MATCH_PARENT + card MATCH_PARENT),
        // which made the content look cramped and the alignment
        // feel off. The card now sits in an outer wrapper with
        // 20dp side margins, like a real dialog.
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
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            // v0.1.152, Fix #12: roomier padding for a premium feel.
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // v0.1.152, Fix #12: icon sits in a tinted circle — the
        // plain icon on white looked bare; the circle makes the
        // popup feel finished and professional.
        // v0.1.155, Fix #34: the v0.1.154 gold circle + "★ PREMIUM"
        // badge are REVERTED — the user never asked for them
        // ("Ipdi kekala, previous yae revert panitu"). Every tool
        // keeps the plain teal-tinted circle, exactly as v0.1.153.
        // Do NOT re-add any premium/gold element here.
        val iconWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
            }
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        val icon = PdfIconView(this).apply {
            kind = tool.kind
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }
        iconWrap.addView(icon)
        card.addView(iconWrap)
        val title = TextView(this).apply {
            text = tool.name
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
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
            // v0.1.153, Fix #21: the bullet block is WRAP_CONTENT
            // and centred as a unit under the centred title, with
            // its lines left-aligned to each other — the old
            // full-width left-aligned block looked lopsided next
            // to the centred icon + title. Bullets stay short
            // (v0.1.152, Fix #14).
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
        // v0.1.151, Fix #1 ROOT CAUSE: a Dialog left at its default
        // WRAP_CONTENT window size measured this card at a collapsed
        // width (icon + padding only), so the explanation wrapped
        // into a sliver and the weight-0 buttons got no width — their
        // labels clipped to nothing. Force the window to the full
        // width (the same pattern SavedDialog already uses) so the
        // text wraps at the real width and the pills get their share.
        // The buttons are plain TextView pills now, not
        // MaterialButtons, so their labels cannot be clipped by
        // Material theming either.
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

    /** Teal filled button (white text) — the app's primary action. */
    private fun styleFilledButton(btn: MaterialButton) {
        btn.backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
        btn.setTextColor(Color.WHITE)
        btn.strokeWidth = 0
        btn.cornerRadius = dp(12)
    }

    /** Teal outline button (white fill, teal text) — secondary action. */
    private fun styleOutlineButton(btn: MaterialButton) {
        btn.backgroundTintList = ColorStateList.valueOf(AppTheme.bg(Color.WHITE))
        btn.setTextColor(getColor(R.color.femilaa_blue))
        btn.strokeColor = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
        btn.strokeWidth = dp(1)
        btn.cornerRadius = dp(12)
    }

    /**
     * View a PDF in the phone's default PDF viewer (v0.1.193).
     * The cached file is opened through FileProvider — it is
     * NEVER published to MediaStore just to preview it (the old
     * viewPdf saved the file to Documents/Femilaa on every View
     * tap). Only the Save button publishes. If the cache file is
     * gone but a published URI exists for it, that is reused.
     */
    private fun viewPdf(file: File) {
        // v0.1.363: shared-entry preparation in the background
        // (large-file copy fallback must not freeze the UI).
        if (!file.exists()) {
            val uri = publishedUris[file]
            if (uri == null) toast("Could not open this PDF")
            else launchPdfViewer(uri)
            return
        }
        SharedFiles.uriForAsync(this, file) { uri ->
            if (isDestroyed || isFinishing) return@uriForAsync
            if (uri == null) toast("Could not open this PDF")
            else launchPdfViewer(uri)
        }
    }

    private fun launchPdfViewer(uri: android.net.Uri) {
        try {
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(view)
        } catch (_: android.content.ActivityNotFoundException) {
            toast("No PDF viewer found")
        } catch (_: Throwable) {
            toast("Couldn't open this PDF")
        }
    }

    /** Small white pill button (teal text, teal stroke) — the
     * proven-white View button pattern from the WebP window:
     * a plain TextView + GradientDrawable, never a MaterialButton
     * (MaterialButton white fill is unreliable, v0.1.144–147). */
    private fun viewPillButton(onClick: () -> Unit): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = "View"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(pdfPillTextColor())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(getColor(R.color.femilaa_surface))
                setStroke((1 * density).toInt(), pdfPillTextColor())
            }
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(40))
            setOnClickListener { onClick() }
        }
    }

    // ------------------------------------------------------------------
    // Small dialogs for the inputs the old form used to hold.
    // ------------------------------------------------------------------




    /** Professional Saved popup for PDFs (v0.1.151, Fix #5): the
     * SAME design as Image tools' SavedDialog — green check,
     * first-page thumbnail, file name, location/size/format, and
     * Open / Share / Done. The old plain AlertDialog ("Saved to
     * Documents/Femilaa/… / DONE OPEN") is gone from every PDF save. */
    // (P-M2): [displayName]/[displaySize] override what the dialog
    // shows when the file handed in is NOT the saved file — Merge
    // deletes its renamed cache copy after publishing, so the dialog
    // gets the byte-identical original merged file for its thumbnail
    // but must still show the SAVED name and size, not "0 B" and an
    // empty thumb from the deleted rename copy. Every other caller
    // omits them and the dialog reads the file itself, as before.
    private fun showSavedPdfDialog(
        outFile: File, savedUri: Uri?,
        displayName: String? = null, displaySize: Long? = null
    ) {
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val density = resources.displayMetrics.density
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
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                (24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (20 * density).toInt()
            )
        }
        val icon = TextView(this).apply {
            text = "✓"
            textSize = 24f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pdfPillFilledColor())
            }
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Saved"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        val thumb = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (120 * density).toInt(), (120 * density).toInt()
            ).apply { topMargin = (16 * density).toInt() }
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
                cornerRadius = 12f * density
            }
        }
        val name = TextView(this).apply {
            text = displayName ?: outFile.name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val details = TextView(this).apply {
            text = "Documents/Femilaa • ${FileUtils.formatSize(displaySize ?: outFile.length())} • PDF"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (4 * density).toInt(), 0, 0)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        fun actionButton(text: String, filled: Boolean): MaterialButton {
            return MaterialButton(this).apply {
                this.text = text
                cornerRadius = (12 * density).toInt()
                setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (4 * density).toInt()
                    marginEnd = (4 * density).toInt()
                }
                if (filled) {
                    setTextColor(Color.WHITE)
                    backgroundTintList = ColorStateList.valueOf(pdfPillFilledColor())
                } else {
                    setTextColor(pdfPillTextColor())
                    backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
                    strokeColor = ColorStateList.valueOf(pdfPillTextColor())
                    strokeWidth = (1 * density).toInt()
                }
            }
        }
        val openBtn = actionButton("Open", false)
        val shareBtn = actionButton("Share", false)
        val doneBtn = actionButton("Done", true)
        openBtn.setOnClickListener {
            if (savedUri != null) {
                try {
                    val view = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(savedUri, "application/pdf")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(view)
                } catch (_: Throwable) {
                    toast("No PDF viewer found")
                }
            }
            dialog.dismiss()
        }
        shareBtn.setOnClickListener {
            if (savedUri != null) {
                try {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, savedUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, "Share"))
                } catch (_: Throwable) {
                    toast("Couldn't share")
                }
            }
            dialog.dismiss()
        }
        doneBtn.setOnClickListener { dialog.dismiss() }
        buttons.addView(openBtn)
        buttons.addView(shareBtn)
        buttons.addView(doneBtn)
        inner.addView(icon)
        inner.addView(title)
        inner.addView(thumb)
        inner.addView(name)
        inner.addView(details)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
        // First-page thumbnail, rendered off the UI thread.
        Thread {
            try {
                val bmp = PdfTools.renderFirstPageThumb(outFile, 240)
                safeUi {
                    if (bmp != null && dialog.isShowing) {
                        thumb.setImageBitmap(bmp)
                    } else if (bmp != null) {
                        // v0.1.260 (audit L-P7): the dialog is gone
                        // — recycle instead of dropping the bitmap.
                        try { bmp.recycle() } catch (_: Throwable) { }
                    }
                }
            } catch (_: Throwable) {
                // No thumbnail — the dialog still works without it.
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Shared helpers.
    // ------------------------------------------------------------------

    // PDF work writes to a temp folder in the app cache; finished files
    // are published to Documents/Femilaa via MediaStore (scoped storage).
    private fun hakunaaCacheDir(): File =
        File(cacheDir, "pdf").apply { mkdirs() }

    private fun publishPdfUri(
        file: File, displayName: String = file.name
    ): Uri? {
        // v0.1.150: reuse a published URI — View + Save of the
        // same file must never create duplicate copies.
        // v0.1.356 (H2): only when the content is unchanged.
        val stamp = "${file.length()}:${file.lastModified()}"
        publishedUris[file]?.let {
            if (publishedStamps[file] == stamp) return it
        }
        val uri = MediaStoreSaver.save(this, file, MediaStoreSaver.Kind.DOCUMENT, displayName)
        if (uri != null) {
            publishedUris[file] = uri
            publishedStamps[file] = stamp
        }
        return uri
    }

    /**
     * GLOBAL unsaved-result rule (v0.1.257, user 2026-12-03
     * 20:23 IST: "Entha file unsave nale.. Cache ku varanum"):
     * move an UNSAVED result file to cacheDir root with a
     * femilaa_ name — that is what CacheManager lists, so the
     * file shows in the Cache tab (name, size, expiry) and can
     * be Restored later. The pdf/ subdir is never listed, so a
     * file left there is invisible. A fresh timestamp restarts
     * the 5-min auto-clear from when it enters Cache. Callers
     * must check publishedUris FIRST — a saved file lives in
     * Files (MediaStore) and must NOT be moved to Cache.
     */
    // (P-M13): returns true only when the file actually arrived
    // in Cache; the destination is unique (millisecond + counter),
    // so two same-name files moved in the same millisecond can
    // never overwrite each other.
    private fun moveUnsavedToCache(f: File): Boolean {
        if (!f.exists()) return false
        // v0.1.260 (audit M-W1): do NOT add a second femilaa_
        // prefix to a file already named femilaa_* — the old
        // code made "femilaa_femilaa_compressed_...pdf", which
        // the Cache tab showed as "hakunaa compressed".
        val base = f.nameWithoutExtension.removePrefix("femilaa_")
        // Keep the real extension (v0.1.260, audit M-P3): the old
        // code forced ".pdf", which would mislabel extracted
        // images / JPG pages moved to Cache.
        val ext = f.extension.ifBlank { "pdf" }
        val stamp = System.currentTimeMillis()
        var dest = File(cacheDir, "femilaa_${base}_$stamp.$ext")
        var n = 2
        while (dest.exists()) {
            dest = File(cacheDir, "femilaa_${base}_${stamp}_$n.$ext")
            n++
        }
        val moved = try { f.renameTo(dest) } catch (_: Throwable) { false }
        if (moved) {
            try { dest.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) { }
            return dest.exists()
        }
        return try {
            f.copyTo(dest, overwrite = false)
            f.delete()
            try { dest.setLastModified(System.currentTimeMillis()) } catch (_: Throwable) { }
            dest.exists()
        } catch (_: Throwable) {
            // A failed copy must not leave a partial file in Cache.
            try { dest.delete() } catch (_: Throwable) { }
            false
        }
    }

    /**
     * (P-M7): checked variant of moveUnsavedToCache for the dismiss
     * paths — a failed move (e.g. storage pressure) used to be
     * silently discarded, so the result stayed invisible in pdf/
     * with no toast and no log. Returns true when there is nothing
     * to move (file already gone) or the move succeeded; logs on a
     * real failure. Dismiss paths toast once if any move failed.
     * Success behaviour is unchanged.
     */
    private fun moveUnsavedToCacheOrWarn(f: File): Boolean {
        if (!f.exists()) return true
        if (moveUnsavedToCache(f)) return true
        Log.w("PdfTools", "Could not move unsaved result to Cache: ${f.name}")
        return false
    }

    /**
     * v0.1.193: shared PREVIEW/result screen — NO direct save.
     * Every tool action builds its result to a cache file, then
     * shows this screen (first-page preview + pages + size +
     * detail line) and ONLY the Save button publishes to
     * MediaStore. Back just closes the screen (the cached result
     * stays in the cache, it is never saved).
     */
    private fun showPdfResultScreen(title: String, outFile: File, pageCount: Int, detailLine: String = "") {
        val root = newToolOverlay(title)
        // v0.1.257: track this result so dismissGenericOverlay
        // can move it to Cache when the user leaves WITHOUT
        // saving (the global unsaved -> Cache rule).
        genericResultFile = outFile
        root.addView(toolFileLine("${outFile.name} • ${FileUtils.formatSize(outFile.length())}"))
        val preview = toolPreviewBox()
        root.addView(preview)
        loadToolPreview(preview, outFile)
        val infoLine = TextView(this).apply {
            text = if (detailLine.isBlank()) {
                "$pageCount page(s) • ${FileUtils.formatSize(outFile.length())}"
            } else {
                "$pageCount page(s) • ${FileUtils.formatSize(outFile.length())}\n$detailLine"
            }
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(infoLine)
        root.addView(toolExplain("Preview looks right? Save it to Documents/Femilaa."))
        val status = toolStatusLine("")
        root.addView(status)
        var saving = false
        root.addView(toolBottomRow("Save") {
            if (saving) return@toolBottomRow
            saving = true
            status.text = "Saving…"
            Thread {
                try {
                    val savedUri = publishPdfUri(outFile)
                    safeUi {
                        if (savedUri != null && genericOverlay == null) {
                            // The user left while saving — the file
                            // IS saved; say so instead of popping
                            // a dialog over the menu.
                            toast("Saved to Documents/Femilaa")
                        } else if (savedUri != null) {
                            dismissGenericOverlay()
                            showSavedPdfDialog(outFile, savedUri)
                        } else {
                            saving = false
                            status.text = "Save failed — try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi {
                        saving = false
                        status.text = "Save failed — try again"
                    }
                }
            }.start()
        })
    }

    /**
     * Per-tool file pick (v0.1.149, Image Tools pattern): tap a tool
     * and the picker opens for THAT tool. The picked PDF is copied
     * to the cache and handed to [action] on the UI thread.
     */
    /**
     * Per-tool file pick (v0.1.149, Image Tools pattern): tap a tool
     * and the picker opens for THAT tool. The picked PDF is copied
     * to the cache and handed to [action] on the UI thread.
     * (P-H1): a locked PDF is caught here, at pick time, for
     * EVERY tool — "This PDF is locked — unlock it first" — so no
     * tool fails generically on it. [allowLocked] is only for
     * Protect/Unlock (C-1): a locked file IS its input.
     * (P-M16): a copy that produced no usable file fails fast
     * here instead of reaching pageInfo as a phantom file.
     */
    private fun pickPdfThen(allowLocked: Boolean = false, action: (File) -> Unit) {
        // (L-8): capture this pick's generation — a callback that
        // lands after a newer pick started (or the user left) must
        // not open its tool screen over the current one.
        val pickGen = ++pdfPickSeq
        singlePdfCallback = { uri ->
            Thread {
                try {
                    val file = copyUriToCacheNamed(uri)
                    if (file == null) {
                        safeUi { toast("Could not open this PDF") }
                        return@Thread
                    }
                    if (!allowLocked && PdfTools.isLocked(file)) {
                        // The rejected pick stops being in-use —
                        // it must not block cache expiry.
                        try { CacheManager.unmarkInUse(file) } catch (_: Throwable) { }
                        pickedInputs.remove(file)
                        safeUi { toast("This PDF is locked — unlock it first") }
                        return@Thread
                    }
                    safeUi {
                        if (pickGen != pdfPickSeq) return@safeUi
                        action(file)
                    }
                } catch (_: Throwable) {
                    safeUi { toast("Could not open this PDF") }
                }
            }.start()
        }
        pickSinglePdf.launch("application/pdf")
    }

    /** Multi-PDF pick for Merge (v0.1.351): a loading screen
     *  with real progress shows immediately; copying, naming
     *  and locked/corrupt checks run one file at a time off the
     *  UI thread. Locked/unreadable files are SKIPPED
     *  individually (named in a notice) — one bad file no
     *  longer cancels the whole pick. Duplicate picks are kept
     *  (merging the same file twice is a valid choice). */
    private fun pickPdfsThen(action: (List<File>, String?) -> Unit) {
        val pickGen = ++pdfPickSeq
        multiPdfCallback = { uris ->
            if (uris.isEmpty()) {
                toast("Pick at least 2 PDFs")
            } else {
                val cancelled = AtomicBoolean(false)
                mergeLoadCancelled = cancelled
                showMergeLoading(uris.size, cancelled)
                Thread {
                    val files = mutableListOf<File>()
                    val skippedLocked = mutableListOf<String>()
                    val skippedInvalid = mutableListOf<String>()
                    try {
                        for ((index, uri) in uris.withIndex()) {
                            if (cancelled.get()) break
                            val file = copyUriToCacheNamed(uri)
                            if (file == null) {
                                skippedInvalid.add(
                                    try {
                                        FileUtils.fileName(contentResolver, uri)
                                    } catch (_: Throwable) { "PDF ${index + 1}" }
                                )
                            } else {
                                when (PdfTools.pdfState(file)) {
                                    PdfTools.PdfState.OK -> files.add(file)
                                    PdfTools.PdfState.LOCKED -> {
                                        skippedLocked.add(file.name)
                                        try { CacheManager.unmarkInUse(file) } catch (_: Throwable) { }
                                        pickedInputs.remove(file)
                                        try { file.delete() } catch (_: Throwable) { }
                                    }
                                    PdfTools.PdfState.INVALID -> {
                                        skippedInvalid.add(file.name)
                                        try { CacheManager.unmarkInUse(file) } catch (_: Throwable) { }
                                        pickedInputs.remove(file)
                                        try { file.delete() } catch (_: Throwable) { }
                                    }
                                }
                            }
                            val done = index + 1
                            safeUi {
                                if (pickGen == pdfPickSeq && !cancelled.get()) {
                                    mergeProgressBar?.max = uris.size
                                    mergeProgressBar?.progress = done
                                    mergeProgressText?.text =
                                        "Loading PDFs… $done of ${uris.size}"
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // Fall through with whatever loaded cleanly.
                    }
                    if (cancelled.get() || pickGen != pdfPickSeq) {
                        for (f in files) {
                            try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
                            pickedInputs.remove(f)
                            try { f.delete() } catch (_: Throwable) { }
                        }
                        return@Thread
                    }
                    val skippedTotal = skippedLocked.size + skippedInvalid.size
                    val notice = if (skippedTotal == 0) null else {
                        val names = (skippedLocked.map { "$it (locked)" } +
                            skippedInvalid.map { "$it (unreadable)" })
                        val shown = names.take(3).joinToString(", ")
                        val more = if (names.size > 3) " +${names.size - 3} more" else ""
                        "$skippedTotal PDF${if (skippedTotal == 1) "" else "s"} skipped: $shown$more"
                    }
                    safeUi {
                        if (pickGen != pdfPickSeq) {
                            for (f in files) {
                                try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
                                pickedInputs.remove(f)
                                try { f.delete() } catch (_: Throwable) { }
                            }
                            return@safeUi
                        }
                        if (files.size < 2) {
                            for (f in files) {
                                try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
                                pickedInputs.remove(f)
                                try { f.delete() } catch (_: Throwable) { }
                            }
                            dismissMergeOverlay()
                            toast(
                                when {
                                    files.size == 1 && skippedTotal > 0 ->
                                        "Only 1 readable PDF — pick at least 2. $notice"
                                    skippedLocked.isNotEmpty() &&
                                        skippedInvalid.isEmpty() ->
                                        "All selected PDFs are locked — unlock them first"
                                    skippedTotal > 0 ->
                                        "No readable PDFs — $notice"
                                    else -> "Pick at least 2 PDFs"
                                }
                            )
                            return@safeUi
                        }
                        if (notice != null) toast(notice)
                        action(files, notice)
                    }
                }.start()
            }
        }
        pickPdfs.launch("application/pdf")
    }

    /** Merge loading screen (v0.1.351): shown the moment the
     *  picker returns, so loading 40 PDFs never looks frozen.
     *  Cancel stops the load and cleans up the copies. */
    private fun showMergeLoading(total: Int, cancelled: AtomicBoolean) {
        // A fresh pick replaces any previous Merge screen state.
        mergeFiles = mutableListOf()
        mergeResultFiles = mutableListOf()
        mergeResultRows = mutableListOf()
        mergeResultSelected = -1
        mergeRunning = false
        currentToolKey = "merge"
        currentToolInput = null
        val root = if (mergeOverlay == null) {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(getColor(R.color.femilaa_surface))
                setPadding(dp(16), statusBarHeightPx() + dp(16), dp(16), dp(16))
                StatusBar.applyNavigationBarBottomPadding(this, dp(16))
                isClickable = true
                isFocusable = true
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }.also {
                findViewById<ViewGroup>(android.R.id.content).addView(it)
                mergeOverlay = it
            }
        } else {
            (mergeOverlay as LinearLayout).apply { removeAllViews() }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissMergeOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Merge PDF"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(32) }
        }
        val bar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = total.coerceAtLeast(1)
            progress = 0
            progressTintList = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
            progressBackgroundTintList = ColorStateList.valueOf(
                AppTheme.progressTrack(Color.parseColor("#E3EAF2"))
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            )
        }
        val text = TextView(this).apply {
            this.text = "Loading PDFs… 0 of $total"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_blue))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val cancelBtn = TextView(this).apply {
            this.text = "Cancel"
            textSize = 15f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setTextColor(getColor(R.color.femilaa_blue))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), getColor(R.color.femilaa_blue))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(20) }
            setOnClickListener {
                cancelled.set(true)
                dismissMergeOverlay()
                toast("Loading cancelled")
            }
        }
        box.addView(bar)
        box.addView(text)
        box.addView(cancelBtn)
        root.addView(box)
        mergeProgressBox = box
        mergeProgressBar = bar
        mergeProgressText = text
        mergeCancelBtn = cancelBtn
    }

    private fun mergePdfs() {
        pickPdfsThen { inputs, notice ->
            showMergeList(inputs, notice)
        }
    }

    /**
     * Merge PDF — file list with FULL drag-and-drop reorder
     * (v0.1.150): every picked PDF shows a clear order number
     * (1, 2, 3…), drag the ☰ handle to move any file anywhere.
     * Merge + Back at the bottom.
     */
    private fun showMergeList(files: List<File>, notice: String? = null) {
        // (P-H8): going Back from Merge results used to reset the
        // result list without moving the old results to Cache —
        // the merged/variant PDFs were orphaned in pdf/. Move
        // them first, exactly like dismissMergeOverlay does.
        for (f in mergeResultFiles) {
            if (!publishedUris.containsKey(f)) {
                moveUnsavedToCache(f)
            }
        }
        mergeFiles = files.toMutableList()
        // (P-M5): Merge now survives a rotation — record the tool
        // key + first input so onSaveInstanceState saves the list
        // (see the "pdf_merge_files" extra) and onCreate restores
        // it in order via reopenTool.
        currentToolKey = "merge"
        currentToolInput = files.firstOrNull()
        for (f in files) trackToolInput(f)
        mergeResultFiles = mutableListOf()
        mergeResultRows = mutableListOf()
        mergeResultSelected = -1
        // (L-4): a fresh pick (or Back from results) drops the old
        // preview + row thumbs — the old preview is no longer
        // displayed (the overlay is rebuilt below) and the old row
        // thumbs belong to the previous file list. Recycle/clear
        // them now instead of leaking one set per Merge run.
        // Row thumbs are only in mergeThumbCache (never in
        // genericOverlayBitmaps), so no other list holds them.
        mergePreviewBitmap?.let { try { it.recycle() } catch (_: Throwable) { } }
        mergePreviewBitmap = null
        for ((_, bmp) in mergeThumbCache) try { bmp.recycle() } catch (_: Throwable) { }
        mergeThumbCache = mutableMapOf()
        mergeAdapter = null
        mergeTouchHelper = null

        val root = if (mergeOverlay == null) {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(getColor(R.color.femilaa_surface))
                // v0.1.151, Fix #7: the overlay sits above the activity's
                // insets, so it adds the status-bar height itself —
                // otherwise the header overlaps the status bar.
                // Fix #9: consume ALL touches — without this, taps on
                // blank space fall through to the menu cards underneath
                // and open other tools.
                setPadding(dp(16), statusBarHeightPx() + dp(16), dp(16), dp(16))
                // 2026-12-07: bottom bar above the nav bar
                // (3-button nav is tall — see StatusBar doc).
                StatusBar.applyNavigationBarBottomPadding(this, dp(16))
                isClickable = true
                isFocusable = true
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            }.also {
                findViewById<ViewGroup>(android.R.id.content).addView(it)
                mergeOverlay = it
            }
        } else {
            (mergeOverlay as LinearLayout).apply { removeAllViews() }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissMergeOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Merge PDF"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        val hint = TextView(this).apply {
            text = "Drag ☰ to reorder — the top file comes first"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        mergeHintText = hint
        root.addView(hint)
        if (notice != null) {
            val noticeView = TextView(this).apply {
                text = notice
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_blue))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            root.addView(noticeView)
        }

        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PdfToolsActivity)
            clipToPadding = false
            setPadding(0, 0, 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        val adapter = MergeAdapter()
        mergeAdapter = adapter
        list.adapter = adapter
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (mergeRunning) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                Collections.swap(mergeFiles, from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                // Renumber every row after a drag (the order badge
                // is position-based, like Image to PDF's Page N).
                adapter.notifyDataSetChanged()
            }
        })
        mergeTouchHelper = touchHelper
        touchHelper.attachToRecyclerView(list)
        root.addView(list)

        // v0.1.351: inline merge progress (bar + stage text +
        // Cancel), hidden until Merge is tapped — no more
        // toast-then-silent-wait.
        val progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
            progressBackgroundTintList = ColorStateList.valueOf(
                AppTheme.progressTrack(Color.parseColor("#E3EAF2"))
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            )
        }
        val progressText = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_blue))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            textSize = 15f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setTextColor(getColor(R.color.femilaa_blue))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), getColor(R.color.femilaa_blue))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                if (!mergeRunning) return@setOnClickListener
                mergeCancelledRef?.set(true)
                isEnabled = false
                alpha = 0.45f
                mergeProgressText?.text = "Cancelling…"
            }
        }
        progressBox.addView(progressBar)
        progressBox.addView(progressText)
        progressBox.addView(cancelBtn)
        root.addView(progressBox)
        mergeProgressBox = progressBox
        mergeProgressBar = progressBar
        mergeProgressText = progressText
        mergeCancelBtn = cancelBtn

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnBack = MaterialButton(this).apply {
            text = "Back"
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { attemptLeavePdf { dismissMergeOverlay() } }
        }
        styleOutlineButton(btnBack)
        val btnMerge = MaterialButton(this).apply {
            text = "Merge"
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { runMerge() }
        }
        styleFilledButton(btnMerge)
        mergeBtn = btnMerge
        bottomRow.addView(btnBack)
        bottomRow.addView(btnMerge)
        root.addView(bottomRow)
        updateMergeButtonState()
    }

    /** Merge button + hint follow the file count (v0.1.351):
     *  fewer than 2 files (after ✕ deletes) disables Merge. */
    private fun updateMergeButtonState() {
        val enough = mergeFiles.size >= 2 && !mergeRunning
        mergeBtn?.isEnabled = enough
        mergeBtn?.alpha = if (enough) 1f else 0.45f
        mergeHintText?.text = when {
            mergeRunning -> "Merging — please wait"
            mergeFiles.size < 2 ->
                "Pick at least 2 PDFs to merge (${mergeFiles.size} selected)"
            else -> "Drag ☰ to reorder — the top file comes first"
        }
    }

    /** One Merge list row: drag handle + order badge + name + size. */
    private inner class MergeAdapter : RecyclerView.Adapter<MergeAdapter.VH>() {
        inner class VH(val row: LinearLayout) : RecyclerView.ViewHolder(row)

        // (P-M10): files whose thumbnail is already rendering —
        // without this, fast scrolling spawned a fresh Thread per
        // bind for the same file (Rotate's thumbRendering set is
        // the pattern this copies).
        private val thumbLoading = mutableSetOf<File>()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val density = resources.displayMetrics.density
            val row = LinearLayout(this@PdfToolsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4); bottomMargin = dp(4) }
                setPadding(dp(8), dp(10), dp(12), dp(10))
            }
            val handle = TextView(this@PdfToolsActivity).apply {
                text = "☰"
                textSize = 20f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(dp(4), dp(4), dp(8), dp(4))
            }
            // v0.1.151, Fix #7: a small first-page preview in the row.
            val thumb = ImageView(this@PdfToolsActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8f * density
                    setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
                }
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(60)).apply {
                    marginEnd = dp(10)
                }
            }
            val badge = TextView(this@PdfToolsActivity).apply {
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(getColor(R.color.femilaa_blue))
                }
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    marginEnd = dp(12)
                }
            }
            val name = TextView(this@PdfToolsActivity).apply {
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val size = TextView(this@PdfToolsActivity).apply {
                textSize = 12f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            }
            // v0.1.351: ✕ deletes this single file from the list.
            val delete = TextView(this@PdfToolsActivity).apply {
                text = "✕"
                textSize = 16f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = "Remove this PDF"
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44)).apply {
                    marginStart = dp(4)
                }
            }
            row.addView(handle)
            row.addView(thumb)
            row.addView(badge)
            row.addView(name)
            row.addView(size)
            row.addView(delete)
            val holder = VH(row)
            handle.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN && !mergeRunning) {
                    mergeTouchHelper?.startDrag(holder)
                }
                false
            }
            delete.setOnClickListener {
                if (mergeRunning) return@setOnClickListener
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION ||
                    pos !in mergeFiles.indices
                ) return@setOnClickListener
                val removed = mergeFiles.removeAt(pos)
                mergeThumbCache.remove(removed)?.let { bmp ->
                    try { bmp.recycle() } catch (_: Throwable) { }
                }
                thumbLoading.remove(removed)
                activeToolInputs.remove(removed)
                try { CacheManager.unmarkInUse(removed) } catch (_: Throwable) { }
                pickedInputs.remove(removed)
                try { removed.delete() } catch (_: Throwable) { }
                if (currentToolInput == removed) {
                    currentToolInput = mergeFiles.firstOrNull()
                }
                notifyItemRemoved(pos)
                // Renumber the rows below the deleted one.
                notifyItemRangeChanged(pos, mergeFiles.size - pos)
                updateMergeButtonState()
            }
            return holder
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val file = mergeFiles[position]
            val row = holder.row
            (row.getChildAt(2) as TextView).text = "${position + 1}"
            (row.getChildAt(3) as TextView).text = file.name
            (row.getChildAt(4) as TextView).text = FileUtils.formatSize(file.length())
            // v0.1.151, Fix #7: first-page thumbnail, rendered off
            // the UI thread and cached per file.
            val thumb = row.getChildAt(1) as ImageView
            thumb.tag = file
            val cached = mergeThumbCache[file]
            if (cached != null) {
                thumb.setImageBitmap(cached)
            } else if (!thumbLoading.contains(file)) {
                thumb.setImageDrawable(null)
                thumbLoading.add(file)
                // v0.1.351: ONE thumbnail thread for the whole
                // list (40 files used to spawn a thread each and
                // decode 240px thumbs) — smooth scrolling, less
                // memory. 160px is plenty for a 44dp row thumb.
                val executor = mergeThumbExecutor
                    ?: java.util.concurrent.Executors
                        .newSingleThreadExecutor().also {
                            mergeThumbExecutor = it
                        }
                try {
                    executor.execute {
                        try {
                            val bmp = PdfTools.renderFirstPageThumb(file, 160)
                            safeUi {
                                thumbLoading.remove(file)
                                if (bmp != null && thumb.tag == file &&
                                    mergeOverlay != null &&
                                    mergeFiles.contains(file)
                                ) {
                                    // Cap the cache: evict eldest.
                                    while (mergeThumbCache.size >= 60) {
                                        val eldest = mergeThumbCache.keys
                                            .firstOrNull { it != file } ?: break
                                        mergeThumbCache.remove(eldest)?.let {
                                            try { it.recycle() } catch (_: Throwable) { }
                                        }
                                    }
                                    mergeThumbCache[file] = bmp
                                    thumb.setImageBitmap(bmp)
                                } else if (bmp != null) {
                                    try { bmp.recycle() } catch (_: Throwable) { }
                                }
                            }
                        } catch (_: Throwable) {
                            safeUi { thumbLoading.remove(file) }
                        }
                    }
                } catch (_: Throwable) {
                    thumbLoading.remove(file)
                }
            } else {
                thumb.setImageDrawable(null)
            }
        }

        override fun getItemCount(): Int = mergeFiles.size
    }


    // ------------------------------------------------------------------
    // Shared page-thumbnail grid (v0.1.153, for Organize + Delete
    // Pages): 3 columns of REAL rendered page previews, tap to
    // select (teal border + checkmark). Organize also gets drag
    // reorder (ItemTouchHelper, attached by the screen) and a "+"
    // add-pages card at the end. Thumbnails render lazily, off the
    // UI thread, and are recycled with the overlay.
    // ------------------------------------------------------------------

    private inner class PageGridAdapter(
        private val items: MutableList<PdfTools.PageRef>,
        private val showAdd: Boolean,
        private val onTap: (Int) -> Unit,
        private val onAdd: (() -> Unit)?,
        // v0.1.198 Fix 1: Delete Pages only — red ✕ badge + red
        // border instead of the blue ✓. Organize keeps blue.
        private val deleteMode: Boolean = false
    ) : RecyclerView.Adapter<PageGridAdapter.PageHolder>() {

        val selected = mutableSetOf<Int>()
        private val thumbs = mutableMapOf<PdfTools.PageRef, Bitmap>()
        private val loading = mutableSetOf<PdfTools.PageRef>()
        // (P-M9): thumbs currently shown in a bound holder — the
        // LRU eviction below must never recycle one of these.
        // Synchronized: the thumb worker reads it (wanted?)
        // while binds mutate it on the UI thread.
        private val visibleItems: MutableSet<PdfTools.PageRef> =
            Collections.synchronizedSet(mutableSetOf<PdfTools.PageRef>())
        // (P-M9): cap on cached thumbs — scrolling a 500-page grid
        // used to keep every thumb in memory at once.
        private val thumbCap = 60
        // v0.1.353 (big-PDF lag fix): one parsed document +
        // one render worker for the whole grid (see
        // ThumbQueue). Registered so dismiss closes the doc.
        private val thumbSession = registerThumbSession()
        private val thumbQueue = ThumbQueue<PdfTools.PageRef>(
            isWanted = { it in visibleItems },
            render = { item ->
                var bmp = thumbSession.render(item.file, item.page, 240)
                if (bmp != null && item.rotation != 0) {
                    val m = Matrix()
                    m.postRotate(item.rotation.toFloat())
                    val rotated = Bitmap.createBitmap(
                        bmp, 0, 0, bmp.width, bmp.height, m, true
                    )
                    bmp.recycle()
                    bmp = rotated
                }
                bmp
            },
            onDrop = { item ->
                // Scrolled away before rendering: clear the
                // loading flag so the next bind re-queues it.
                safeUi { loading.remove(item) }
            },
            deliver = { item, finalBmp ->
                safeUi {
                    loading.remove(item)
                    if (finalBmp != null && genericOverlay != null &&
                        !thumbSession.isClosed() && item in items) {
                        thumbs[item] = finalBmp
                        genericOverlayBitmaps.add(finalBmp)
                        // (P-M9): LRU-cap the cache — evict the
                        // eldest thumbs that are NOT currently
                        // displayed (a displayed bitmap must
                        // never be recycled under its holder).
                        while (thumbs.size > thumbCap) {
                            val eldest = thumbs.keys.firstOrNull {
                                it != item && it !in visibleItems
                            } ?: break
                            val old = thumbs.remove(eldest)
                            if (old != null) {
                                genericOverlayBitmaps.remove(old)
                                try { old.recycle() } catch (_: Throwable) { }
                            }
                        }
                        // v0.1.353: refresh ONLY the cells showing
                        // this page (duplicates included) — the
                        // old notifyDataSetChanged rebound every
                        // visible cell per thumbnail, which with
                        // 390 pages kept the UI thread saturated.
                        for (i in items.indices) {
                            if (items[i] == item) notifyItemChanged(i)
                        }
                    } else if (finalBmp != null) {
                        try { finalBmp.recycle() } catch (_: Throwable) { }
                    }
                }
            }
        )

        /** (LOW): drop a page's cached thumbnail (recycled) — used
         *  when Rotate/Delete replaces the page, so the old bitmap
         *  does not pile up until the screen is dismissed. */
        fun evictThumb(item: PdfTools.PageRef) {
            val old = thumbs.remove(item)
            loading.remove(item)
            if (old != null) {
                genericOverlayBitmaps.remove(old)
                try { old.recycle() } catch (_: Throwable) { }
            }
        }

        inner class PageHolder(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
            val thumbWrap: FrameLayout = root.findViewWithTag("wrap")!!
            val thumb: ImageView = root.findViewWithTag("thumb")!!
            val check: TextView = root.findViewWithTag("check")!!
            val label: TextView = root.findViewWithTag("label")!!
            // (P-M9): the item this holder currently shows, so
            // onViewRecycled can drop it from visibleItems.
            var item: PdfTools.PageRef? = null
        }

        override fun onViewRecycled(holder: PageHolder) {
            // (P-M9): the holder is off-screen now — its thumb may
            // be evicted (it is re-rendered on the next bind).
            holder.item?.let { visibleItems.remove(it) }
            holder.item = null
            super.onViewRecycled(holder)
        }

        override fun getItemViewType(position: Int): Int {
            return if (showAdd && position == items.size) 1 else 0
        }

        override fun getItemCount(): Int = items.size + if (showAdd) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val density = parent.context.resources.displayMetrics.density
            val cell = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(
                        (4 * density).toInt(), (4 * density).toInt(),
                        (4 * density).toInt(), (4 * density).toInt()
                    )
                }
            }
            if (viewType == 1) {
                // "+" add-pages card.
                val add = TextView(parent.context).apply {
                    text = "+"
                    textSize = 36f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(getColor(R.color.femilaa_blue))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 12f * density
                        setColor(AppTheme.bg(Color.parseColor("#F5F8FF")))
                        setStroke((1 * density).toInt(), getColor(R.color.femilaa_blue))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (118 * density).toInt()
                    )
                }
                add.setOnClickListener { onAdd?.invoke() }
                cell.addView(add)
                val label = TextView(parent.context).apply {
                    text = "Add pages"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(getColor(R.color.femilaa_text_secondary))
                    tag = "label"
                    setPadding(0, (4 * density).toInt(), 0, 0)
                }
                cell.addView(label)
                // Unused views for the holder — hidden.
                val wrap = FrameLayout(parent.context).apply {
                    tag = "wrap"
                    visibility = View.GONE
                }
                val thumb = ImageView(parent.context).apply { tag = "thumb" }
                val check = TextView(parent.context).apply { tag = "check" }
                wrap.addView(thumb)
                wrap.addView(check)
                cell.addView(wrap)
                return PageHolder(cell)
            }
            val wrap = FrameLayout(parent.context).apply {
                tag = "wrap"
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (118 * density).toInt()
                )
            }
            val thumb = ImageView(parent.context).apply {
                tag = "thumb"
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
                }
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            wrap.addView(thumb)
            val check = TextView(parent.context).apply {
                tag = "check"
                // v0.1.198 Fix 1: Delete Pages shows a red ✕ (not
                // the blue ✓) so the badge reads as delete.
                text = if (deleteMode) "✕" else "✓"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(AppTheme.bg(
                        if (deleteMode) Color.parseColor("#E53935")
                        else getColor(R.color.femilaa_blue)
                    ))
                }
                layoutParams = FrameLayout.LayoutParams(
                    (26 * density).toInt(), (26 * density).toInt()
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    setMargins(0, (6 * density).toInt(), (6 * density).toInt(), 0)
                }
                visibility = View.GONE
            }
            wrap.addView(check)
            cell.addView(wrap)
            val label = TextView(parent.context).apply {
                tag = "label"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(0, (4 * density).toInt(), 0, 0)
            }
            cell.addView(label)
            return PageHolder(cell)
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            if (getItemViewType(position) == 1) return
            val item = items[position]
            holder.item = item
            visibleItems.add(item)
            holder.label.text = "Page ${item.page + 1}"
            val isSel = selected.contains(position)
            holder.check.visibility = if (isSel) View.VISIBLE else View.GONE
            holder.thumbWrap.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * holder.root.resources.displayMetrics.density
                setColor(Color.TRANSPARENT)
                if (isSel) {
                    // v0.1.198 Fix 1: red border in Delete Pages.
                    setStroke(
                        (2 * holder.root.resources.displayMetrics.density).toInt(),
                        AppTheme.border(
                            if (deleteMode) Color.parseColor("#E53935")
                            else getColor(R.color.femilaa_blue)
                        )
                    )
                }
            }
            holder.thumbWrap.clipToOutline = true
            val bmp = thumbs[item]
            if (bmp != null) {
                holder.thumb.setImageBitmap(bmp)
            } else {
                holder.thumb.setImageBitmap(null)
                loadThumb(item)
            }
            holder.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos >= items.size) return@setOnClickListener
                onTap(pos)
            }
        }

        private fun loadThumb(item: PdfTools.PageRef) {
            if (thumbs.containsKey(item) || loading.contains(item)) return
            loading.add(item)
            // v0.1.353: queue on the single worker instead of a
            // thread + full PDF parse per cell.
            thumbQueue.enqueue(item)
        }
    }

    private fun runMerge() {
        if (mergeRunning) return
        if (mergeFiles.size < 2) {
            toast("Pick at least 2 PDFs")
            return
        }
        val inputs = mergeFiles.toList()
        val cancelled = AtomicBoolean(false)
        mergeCancelledRef = cancelled
        mergeRunning = true
        updateMergeButtonState()
        mergeBtn?.text = "Merging…"
        mergeProgressBox?.visibility = View.VISIBLE
        mergeProgressBar?.max = 100
        mergeProgressBar?.progress = 0
        mergeProgressText?.text = "Merging… 0 of ${inputs.size}"
        mergeCancelBtn?.isEnabled = true
        mergeCancelBtn?.alpha = 1f
        val job = startPdfJob()
        Thread {
            val merged = File(
                hakunaaCacheDir(),
                "femilaa_merged_${System.currentTimeMillis()}.pdf"
            )
            val comp = File(
                hakunaaCacheDir(),
                "femilaa_merged_comp_${System.currentTimeMillis()}.pdf"
            )
            val extreme = File(
                hakunaaCacheDir(),
                "femilaa_merged_extreme_${System.currentTimeMillis()}.pdf"
            )
            fun cleanupTemps() {
                for (f in listOf(merged, comp, extreme)) {
                    try { f.delete() } catch (_: Throwable) { }
                }
            }
            fun restoreUi(message: String?) {
                safeUi {
                    if (!jobAlive(job) || mergeOverlay == null) return@safeUi
                    mergeRunning = false
                    mergeBtn?.text = "Merge"
                    mergeProgressBox?.visibility = View.GONE
                    updateMergeButtonState()
                    if (message != null) toast(message)
                }
            }
            try {
                // Stage 1 (0-60%): merge one file at a time.
                val ok = PdfTools.merge(
                    inputs, merged,
                    onProgress = { done, total ->
                        safeUi {
                            if (!jobAlive(job) || mergeOverlay == null) {
                                return@safeUi
                            }
                            mergeProgressBar?.progress =
                                (done * 60 / total.coerceAtLeast(1))
                            mergeProgressText?.text =
                                "Merging… $done of $total"
                        }
                    },
                    isCancelled = { cancelled.get() }
                )
                if (cancelled.get()) {
                    cleanupTemps()
                    restoreUi("Merge cancelled")
                    return@Thread
                }
                if (!ok || !merged.exists()) {
                    cleanupTemps()
                    restoreUi("Merge failed — check the files and try again")
                    return@Thread
                }
                // Stages 2-3: compressed variants (merge-only
                // algorithm, v0.1.351). Dropped honestly if not
                // smaller than the merged original.
                val variants = mutableListOf<Triple<String, File, Long>>()
                safeUi {
                    if (jobAlive(job) && mergeOverlay != null) {
                        mergeProgressText?.text = "Compressing result…"
                    }
                }
                val compResult = PdfTools.compressForMergeResult(
                    merged, comp, 120, 0.75f,
                    onPage = { page, totalPages ->
                        safeUi {
                            if (!jobAlive(job) || mergeOverlay == null) {
                                return@safeUi
                            }
                            val frac = if (totalPages > 0) {
                                page.toFloat() / totalPages
                            } else 0f
                            mergeProgressBar?.progress =
                                60 + (frac * 20).toInt()
                            mergeProgressText?.text =
                                "Compressing result… page $page of $totalPages"
                        }
                    },
                    isCancelled = { cancelled.get() }
                )
                if (cancelled.get()) {
                    cleanupTemps()
                    restoreUi("Merge cancelled")
                    return@Thread
                }
                if (compResult >= 0 && comp.exists() &&
                    comp.length() < merged.length()
                ) {
                    variants.add(
                        Triple(
                            "Compressed • 120 DPI, JPEG 75%",
                            comp, comp.length()
                        )
                    )
                } else {
                    try { comp.delete() } catch (_: Throwable) { }
                }
                val extremeResult = PdfTools.compressForMergeResult(
                    merged, extreme, 72, 0.50f,
                    onPage = { page, totalPages ->
                        safeUi {
                            if (!jobAlive(job) || mergeOverlay == null) {
                                return@safeUi
                            }
                            val frac = if (totalPages > 0) {
                                page.toFloat() / totalPages
                            } else 0f
                            mergeProgressBar?.progress =
                                80 + (frac * 20).toInt()
                            mergeProgressText?.text =
                                "Compressing result… page $page of $totalPages"
                        }
                    },
                    isCancelled = { cancelled.get() }
                )
                if (cancelled.get()) {
                    cleanupTemps()
                    restoreUi("Merge cancelled")
                    return@Thread
                }
                if (extremeResult >= 0 && extreme.exists() &&
                    extreme.length() < merged.length()
                ) {
                    variants.add(
                        Triple(
                            "Extreme • 72 DPI, JPEG 50%",
                            extreme, extreme.length()
                        )
                    )
                } else {
                    try { extreme.delete() } catch (_: Throwable) { }
                }
                safeUi {
                    if (!jobAlive(job) || mergeOverlay == null) {
                        // User left while merging: dismiss already
                        // ran; temps are unsaved results — move
                        // the merged file to Cache, drop variants.
                        mergeRunning = false
                        if (!cancelled.get() && merged.exists()) {
                            moveUnsavedToCache(merged)
                        } else {
                            try { merged.delete() } catch (_: Throwable) { }
                        }
                        for ((_, f, _) in variants) {
                            try { f.delete() } catch (_: Throwable) { }
                        }
                        return@safeUi
                    }
                    mergeRunning = false
                    mergeBtn?.text = "Merge"
                    mergeProgressBar?.progress = 100
                    showMergeResults(merged, variants)
                }
            } catch (_: Throwable) {
                cleanupTemps()
                if (cancelled.get()) {
                    restoreUi("Merge cancelled")
                } else {
                    restoreUi("Merge failed — check the files and try again")
                }
            }
        }.start()
    }

    /**
     * Merge RESULT page (v0.1.150): THREE size levels with REAL
     * sizes (Original + compressed versions), a FILE RENAME field,
     * Save + Back. After save, the professional Saved dialog.
     */
    private fun showMergeResults(merged: File, variants: List<Triple<String, File, Long>>) {
        val root = mergeOverlay as? LinearLayout ?: return
        root.removeAllViews()
        mergeProgressBox = null
        mergeProgressBar = null
        mergeProgressText = null
        mergeCancelBtn = null
        mergeBtn = null
        mergeHintText = null
        mergeResultFiles = mutableListOf()
        mergeResultRows = mutableListOf()
        mergeResultSelected = -1

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissMergeOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Merge result"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        // v0.1.151, Fix #8: a preview of the merged PDF on top,
        // plus a short info line — the old screen was a bare
        // filename field over a big empty gap.
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(12) }
        }
        root.addView(preview)
        val infoLine = TextView(this).apply {
            text = "Merged from ${mergeFiles.size} files"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        root.addView(infoLine)
        Thread {
            try {
                val bmp = PdfTools.renderFirstPageThumb(merged, 480)
                val pages = PdfTools.pageInfo(merged, 0)?.first
                safeUi {
                    if (mergeOverlay == null) {
                        // (P-M14): the user left while the preview
                        // rendered — recycle instead of leaking it.
                        try { bmp?.recycle() } catch (_: Throwable) { }
                        return@safeUi
                    }
                    if (bmp != null) {
                        // (L-4): recycle the previous results preview
                        // before overwriting it — it is no longer
                        // displayed (this screen rebuilds its preview).
                        mergePreviewBitmap?.let { old ->
                            if (old !== bmp) try { old.recycle() } catch (_: Throwable) { }
                        }
                        mergePreviewBitmap = bmp
                        preview.setImageBitmap(bmp)
                    }
                    if (pages != null) {
                        infoLine.text = "$pages pages • merged from ${mergeFiles.size} files"
                    }
                }
            } catch (_: Throwable) {
                // No preview — the result screen still works.
            }
        }.start()

        val nameLabel = TextView(this).apply {
            text = "File name"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(8)
            }
        }
        root.addView(nameLabel)
        val defaultName = mergeFiles.firstOrNull()?.nameWithoutExtension?.let { "${it}_merged.pdf" }
            ?: "femilaa_merged.pdf"
        // v0.1.151, Fix #8: the filename sits in a proper rounded
        // box, not a bare underline.
        val nameBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = inputBoxBackground()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        etMergeName = EditText(this).apply {
            setText(defaultName)
            textSize = 14f
            background = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        nameBox.addView(etMergeName)
        root.addView(nameBox)

        val sizesLabel = TextView(this).apply {
            text = "Choose a size"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(4)
            }
        }
        root.addView(sizesLabel)

        // (P-H9): variants are only kept when SMALLER than the
        // merged file, so the saved % is against the merged file —
        // the sum of the inputs is usually slightly SMALLER than
        // the merged file, which used to print "saved -2%".
        val total = merged.length()
        val originalRow = buildMergeResultRow(
            "Original", "${FileUtils.formatSize(merged.length())} • no recompression", merged
        )
        root.addView(originalRow)
        mergeResultRows.add(originalRow)
        mergeResultFiles.add(merged)
        for ((label, file, size) in variants) {
            val sizeText = "${FileUtils.formatSize(size)} • saved ${FileUtils.savedPercent(total, size)}"
            val row = buildMergeResultRow(label, sizeText, file)
            root.addView(row)
            mergeResultRows.add(row)
            mergeResultFiles.add(file)
        }
        selectMergeResult(0)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(spacer)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val btnBack = MaterialButton(this).apply {
            text = "Back"
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { showMergeList(mergeFiles) }
        }
        styleOutlineButton(btnBack)
        val btnSave = MaterialButton(this).apply {
            text = "Save"
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { saveMergeResult() }
        }
        styleFilledButton(btnSave)
        bottomRow.addView(btnBack)
        bottomRow.addView(btnSave)
        root.addView(bottomRow)
    }

    private fun buildMergeResultRow(label: String, sizeText: String, file: File): LinearLayout {
        val density = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            val outValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            foreground = getDrawable(outValue.resourceId)
        }
        row.setOnClickListener {
            val idx = mergeResultRows.indexOf(row)
            if (idx >= 0) selectMergeResult(idx)
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvLabel = TextView(this).apply {
            text = label
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val tvSize = TextView(this).apply {
            text = sizeText
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        left.addView(tvLabel)
        left.addView(tvSize)
        val viewPill = viewPillButton { viewPdf(file) }
        val check = TextView(this).apply {
            text = "✓"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_blue))
            visibility = View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        row.addView(left)
        row.addView(viewPill)
        row.addView(check)
        return row
    }

    private fun selectMergeResult(index: Int) {
        mergeResultSelected = index
        val density = resources.displayMetrics.density
        for (i in mergeResultRows.indices) {
            val row = mergeResultRows[i]
            val selected = i == index
            row.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                if (selected) {
                    setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                    setStroke((2 * density).toInt(), getColor(R.color.femilaa_blue))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
            }
            val check = row.getChildAt(2) as TextView
            check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun saveMergeResult() {
        // (P-M15): double-tap guard (publishPdfUri dedupes the URI,
        // but a double tap used to show the Saved dialog twice).
        if (savingMerge) return
        if (mergeResultSelected < 0 || mergeResultSelected >= mergeResultFiles.size) {
            toast("Pick a size first")
            return
        }
        val file = mergeResultFiles[mergeResultSelected]
        if (!file.exists()) {
            toast("That result is gone — merge again")
            return
        }
        savingMerge = true
        var name = etMergeName?.text?.toString()?.trim() ?: ""
        if (name.isBlank()) name = "femilaa_merged.pdf"
        name = name.replace("/", "_").replace("\\", "_")
        if (!name.endsWith(".pdf", ignoreCase = true)) name += ".pdf"
        // v0.1.356 (H2): publish from a UNIQUE temp file with
        // the chosen display name — the old same-name temp
        // (femilaa_merged.pdf) hit publishPdfUri's cache on a
        // re-merge and saved the PREVIOUS merged PDF.
        val renamed = File(
            hakunaaCacheDir(),
            "femilaa_merged_save_${System.currentTimeMillis()}.pdf"
        )
        Thread {
            try {
                file.copyTo(renamed, overwrite = true)
                val savedUri = publishPdfUri(renamed, name)
                safeUi {
                    if (savedUri != null && mergeOverlay != null) {
                        // v0.1.260 (audit M-P4): the ORIGINAL merged
                        // file is byte-identical to the renamed file
                        // just published — mark it published too, so
                        // dismissMergeOverlay does NOT move it to
                        // Cache as a duplicate of the saved file.
                        publishedUris[file] = savedUri
                        // (LOW): the renamed cache copy is a twin of
                        // the published file — delete it now that
                        // the save succeeded, instead of leaving it
                        // in pdf/ for cache expiry.
                        // (P-M2): the dialog used to get [renamed]
                        // AFTER this delete — "0 B" + empty thumb.
                        // Pass the ORIGINAL merged file instead: it
                        // is byte-identical, still exists, and is
                        // already in publishedUris (marked above),
                        // so dismissMergeOverlay will not move it to
                        // Cache and nothing deletes it while the
                        // dialog is open. Open/Share still use
                        // savedUri. Name/size are captured from the
                        // rename copy before it is deleted, so the
                        // dialog shows the SAVED name and real size.
                        val savedName = name
                        val savedSize = renamed.length()
                        try { renamed.delete() } catch (_: Throwable) { }
                        savingMerge = false
                        dismissMergeOverlay()
                        showSavedPdfDialog(file, savedUri, savedName, savedSize)
                    } else if (savedUri != null) {
                        savingMerge = false
                        toast("Saved to Documents/Femilaa")
                    } else {
                        savingMerge = false
                        toast("Save failed — try again")
                    }
                }
            } catch (_: Throwable) {
                safeUi { savingMerge = false; toast("Save failed — try again") }
            }
        }.start()
    }

    private fun dismissMergeOverlay() {
        val overlay = mergeOverlay ?: return
        // v0.1.351: leaving cancels any load/merge in progress;
        // the worker checks the flag, deletes its temps and
        // never paints UI after this.
        mergeLoadCancelled.set(true)
        mergeCancelledRef?.set(true)
        mergeRunning = false
        try { mergeThumbExecutor?.shutdownNow() } catch (_: Throwable) { }
        mergeThumbExecutor = null
        // (P-H3/P-M6a/P-M1): same as dismissGenericOverlay.
        // (P-M6b): releaseToolInputs runs BEFORE the merge inputs
        // are deleted below — deleting a file still marked in-use
        // left stale registry entries.
        cancelPdfJobs()
        releaseToolInputs()
        currentToolKey = null
        currentToolInput = null
        findViewById<ViewGroup>(android.R.id.content).removeView(overlay)
        mergeOverlay = null
        mergeAdapter = null
        mergeTouchHelper = null
        var mergeCacheMoveFailed = false
        for (f in mergeResultFiles) {
            // v0.1.257 (global unsaved -> Cache rule): an unsaved
            // merged result goes to Cache, it is NOT deleted.
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) mergeCacheMoveFailed = true
            }
        }
        if (mergeCacheMoveFailed) toast("Couldn't move an unsaved file to Cache")
        mergeResultFiles = mutableListOf()
        mergeResultRows = mutableListOf()
        mergeResultSelected = -1
        etMergeName = null
        mergeBtn = null
        mergeHintText = null
        mergeProgressBox = null
        mergeProgressBar = null
        mergeProgressText = null
        mergeCancelBtn = null
        for ((_, bmp) in mergeThumbCache) try { bmp.recycle() } catch (_: Throwable) { }
        mergeThumbCache = mutableMapOf()
        mergePreviewBitmap?.recycle()
        mergePreviewBitmap = null
        // The picked input files are cache copies — safe to drop.
        for (f in mergeFiles) try { f.delete() } catch (_: Throwable) { }
        mergeFiles = mutableListOf()
    }

    private fun splitPdf() {
        pickPdfThen { input ->
            Thread {
                try {
                    val info = PdfTools.pageInfo(input, 0)
                    safeUi {
                        if (info == null) {
                            toast("Could not open this PDF")
                        } else {
                            showSplitOptions(input, info.first)
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { toast("Could not open this PDF") }
                }
            }.start()
        }
    }

    /**
     * Split PDF — professional options (v0.1.150): the PDF's page
     * count is shown clearly, then 3 ways to split — by page
     * range, every N pages, or single pages. Best judgment layout,
     * matching the app's professional style.
     */
    private fun showSplitOptions(input: File, total: Int) {
        trackToolInput(input)
        currentToolKey = "split"
        currentToolInput = input
        // Going back from results: unsaved old results go to
        // Cache (v0.1.257 global rule) — they are NOT dropped.
        for (f in splitResultFiles) {
            // v0.1.257 (global unsaved -> Cache rule): an unsaved
            // split result goes to Cache, it is NOT deleted.
            if (!publishedUris.containsKey(f)) {
                moveUnsavedToCache(f)
            }
        }
        splitResultFiles = mutableListOf()
        splitInput = input
        splitPageCount = total
        splitOption = 0

        val root = if (splitOverlay == null) {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(getColor(R.color.femilaa_surface))
                // v0.1.151, Fix #7: the overlay sits above the activity's
                // insets, so it adds the status-bar height itself —
                // otherwise the header overlaps the status bar.
                // Fix #9: consume ALL touches — without this, taps on
                // blank space fall through to the menu cards underneath
                // and open other tools.
                setPadding(dp(16), statusBarHeightPx() + dp(16), dp(16), dp(16))
                // 2026-12-07: bottom bar above the nav bar
                // (3-button nav is tall — see StatusBar doc).
                StatusBar.applyNavigationBarBottomPadding(this, dp(16))
                isClickable = true
                isFocusable = true
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            }.also {
                findViewById<ViewGroup>(android.R.id.content).addView(it)
                splitOverlay = it
            }
        } else {
            (splitOverlay as LinearLayout).apply { removeAllViews() }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissSplitOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Split PDF"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        val fileLine = TextView(this).apply {
            text = "${input.name} • $total page(s)"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(fileLine)

        // v0.1.152, Fix #13: TOP PREVIEW (first page) like Smart —
        // the user asked for a preview at the top of Split too.
        ivSplitPreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(12) }
        }
        root.addView(ivSplitPreview)
        splitPreviewBitmap?.recycle()
        splitPreviewBitmap = null
        Thread {
            try {
                val thumb = PdfTools.renderFirstPageThumb(input, 480)
                safeUi {
                    if (thumb != null && splitOverlay != null) {
                        splitPreviewBitmap = thumb
                        ivSplitPreview?.setImageBitmap(thumb)
                    } else if (thumb != null) {
                        // (P-M14): the screen is gone — recycle
                        // instead of dropping the bitmap unrecycled.
                        try { thumb.recycle() } catch (_: Throwable) { }
                    }
                }
            } catch (_: Throwable) { }
        }.start()

        val optionsLabel = TextView(this).apply {
            text = "How do you want to split it?"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        root.addView(optionsLabel)

        val optionRows = mutableListOf<LinearLayout>()
        val optionInputs = mutableListOf<View>()
        val optionDefs = listOf(
            Triple("By page range", "Each range becomes one PDF", "e.g. 1-3, 4-6"),
            Triple("Every N pages", "Split into equal chunks of N pages", "e.g. 5"),
            Triple("Single pages", "One PDF per page", "e.g. 1,3,5 — empty = all pages")
        )
        for (i in optionDefs.indices) {
            val (optTitle, optSub, optHint) = optionDefs[i]
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * resources.displayMetrics.density
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke((1 * resources.displayMetrics.density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                // v0.1.152, Fix #13: roomier cards — the old
                // 12dp padding felt cramped next to the preview.
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
            }
            // v0.1.151, Fix #9: title + subtitle on the left, a
            // check on the selected option on the right.
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvOptTitle = TextView(this).apply {
                text = optTitle
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            }
            val tvOptSub = TextView(this).apply {
                text = optSub
                textSize = 12f
                setTextColor(getColor(R.color.femilaa_text_secondary))
            }
            textCol.addView(tvOptTitle)
            textCol.addView(tvOptSub)
            val check = TextView(this).apply {
                text = "✓"
                textSize = 20f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_blue))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            }
            val headRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            headRow.addView(textCol)
            headRow.addView(check)
            row.addView(headRow)
            var inputView: View? = null
            if (optHint != null) {
                val et = EditText(this).apply {
                    hint = optHint
                    textSize = 14f
                    inputType = if (i == 1) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
                    background = inputBoxBackground()
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                    visibility = View.GONE
                }
                inputView = et
                row.addView(et)
            }
            if (i == 0) etSplitRange = inputView as? EditText
            if (i == 1) etSplitEvery = inputView as? EditText
            if (i == 2) etSplitSingle = inputView as? EditText
            optionInputs.add(inputView ?: View(this).apply { visibility = View.GONE })
            row.setOnClickListener { selectSplitOption(optionRows, optionInputs, i) }
            optionRows.add(row)
            root.addView(row)
        }
        selectSplitOption(optionRows, optionInputs, 0)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(spacer)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val btnBack = MaterialButton(this).apply {
            text = "Back"
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { attemptLeavePdf { dismissSplitOverlay() } }
        }
        styleOutlineButton(btnBack)
        val btnSplit = MaterialButton(this).apply {
            text = "Split"
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener {
                if (splitRunning) {
                    // v0.1.358 (M1): visible Cancel for a big
                    // split — bumps the job generation, the
                    // engine checks it between parts/pages.
                    cancelPdfJobs()
                    splitRunning = false
                    text = "Split"
                    toast("Split cancelled")
                } else {
                    runSplit()
                }
            }
        }
        btnSplitRef = btnSplit
        styleFilledButton(btnSplit)
        bottomRow.addView(btnBack)
        bottomRow.addView(btnSplit)
        root.addView(bottomRow)
    }

    private fun selectSplitOption(
        rows: List<LinearLayout>, inputs: List<View>, selected: Int
    ) {
        splitOption = selected
        val density = resources.displayMetrics.density
        for (i in rows.indices) {
            val row = rows[i]
            val isSel = i == selected
            row.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                if (isSel) {
                    setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                    setStroke((2 * density).toInt(), getColor(R.color.femilaa_blue))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
            }
            inputs[i].visibility = if (isSel) View.VISIBLE else View.GONE
            // v0.1.151: a check on the selected option.
            val headRow = row.getChildAt(0) as LinearLayout
            (headRow.getChildAt(1) as TextView).visibility =
                if (isSel) View.VISIBLE else View.GONE
        }
    }

    /** Parse "1-3, 4-6" into a list of page sets (one per range). Null if invalid. */
    private fun parseSplitRanges(text: String, total: Int): List<Set<Int>>? {
        val parts = text.split(",")
        // More ranges than pages can only be duplicates — cap
        // before expanding anything.
        if (parts.size > total) return null
        val out = mutableListOf<Set<Int>>()
        for (part in parts) {
            val t = part.trim()
            if (t.isEmpty()) return null
            if (t.contains("-")) {
                val bits = t.split("-")
                if (bits.size != 2) return null
                // v0.1.356 (H1 clamp): Long parsing (no
                // overflow on 1-9999999999); the range END
                // clamps to the last page (1-999 on 390 pages
                // = 1-390). A start below 1, a start beyond
                // the last page, or start > end is invalid.
                val a = bits[0].trim().toLongOrNull() ?: return null
                val bRaw = bits[1].trim().toLongOrNull() ?: return null
                if (a < 1 || a > total || a > bRaw) return null
                val b = minOf(bRaw, total.toLong()).toInt()
                out.add((a.toInt()..b).toSet())
            } else {
                val n = t.toLongOrNull() ?: return null
                if (n < 1 || n > total) return null
                out.add(setOf(n.toInt()))
            }
        }
        return if (out.isEmpty()) null else out
    }

    /** True only if every page/range in [text] lies within
     *  1..[total]. Checked with Long parsing and a part-count
     *  cap, so a huge range is rejected before any expansion. */
    private fun isValidSplitSelection(text: String, total: Int): Boolean {
        val parts = text.split(",")
        if (parts.size > total) return false
        for (part in parts) {
            val t = part.trim()
            if (t.isEmpty()) return false
            if (t.contains("-")) {
                val bits = t.split("-")
                if (bits.size != 2) return false
                val a = bits[0].trim().toLongOrNull() ?: return false
                val b = bits[1].trim().toLongOrNull() ?: return false
                // v0.1.358 (M1): single-pages mode clamps the
                // range end to the last page, exactly like
                // range mode (111-1000 on 390 = 111-390).
                if (a < 1 || a > total || a > b) return false
            } else {
                val n = t.toLongOrNull() ?: return false
                if (n < 1 || n > total) return false
            }
        }
        return true
    }

    /** v0.1.358 (M1): page selection with range-end clamp. */
    private fun parseClampedSelection(text: String, total: Int): Set<Int>? {
        val out = mutableSetOf<Int>()
        for (part in text.split(",")) {
            val t = part.trim()
            if (t.isEmpty()) return null
            if (t.contains("-")) {
                val bits = t.split("-")
                if (bits.size != 2) return null
                val a = bits[0].trim().toLongOrNull() ?: return null
                val bRaw = bits[1].trim().toLongOrNull() ?: return null
                if (a < 1 || a > total || a > bRaw) return null
                val b = minOf(bRaw, total.toLong()).toInt()
                for (n in a.toInt()..b) out.add(n)
            } else {
                val n = t.toLongOrNull() ?: return null
                if (n < 1 || n > total) return null
                out.add(n.toInt())
            }
            if (out.size > total) return null
        }
        return if (out.isEmpty()) null else out
    }

    private fun runSplit() {
        val input = splitInput ?: return
        val total = splitPageCount
        if (total < 1) {
            toast("Could not read this PDF")
            return
        }
        splitRunning = true
        btnSplitRef?.text = "Cancel"
        toast("Splitting PDF…")
        // (P-H3): the job checks its generation between ranges so
        // leaving mid-split stops it instead of resurrecting the
        // results screen. (P-H10): failed ranges are counted, not
        // silently skipped.
        val job = startPdfJob()
        Thread {
            try {
                val outDir = File(hakunaaCacheDir(), "split_${System.currentTimeMillis()}").apply { mkdirs() }
                val created = mutableListOf<File>()
                var failed = 0
                when (splitOption) {
                    0 -> {
                        val text = runOnUiThreadBlocking { etSplitRange?.text?.toString()?.trim() ?: "" }
                        val ranges = parseSplitRanges(text, total)
                        if (ranges == null) {
                            safeUi { if (!jobAlive(job)) return@safeUi; splitRunning = false; btnSplitRef?.text = "Split"; toast("Type valid ranges within 1-$total, e.g. 1-3, 4-6") }
                            return@Thread
                        }
                        // v0.1.353: one parse for all ranges
                        // (was a full parse per range).
                        // v0.1.358 (M1): duplicate ranges
                        // (1-3,1-3) shared one filename — the
                        // second overwrote the first and the
                        // count lied. Each occurrence gets
                        // its own file (…_2, …_3).
                        val seenNames = mutableMapOf<String, Int>()
                        val parts = ranges.mapNotNull { range ->
                            val first = range.minOrNull()
                            val last = range.maxOrNull()
                            if (first == null || last == null) null
                            else {
                                val baseName = "femilaa_split_$first-$last"
                                val occ = (seenNames[baseName] ?: 0) + 1
                                seenNames[baseName] = occ
                                val fileName = if (occ == 1) {
                                    "$baseName.pdf"
                                } else {
                                    "${baseName}_$occ.pdf"
                                }
                                Triple(File(outDir, fileName), first, last)
                            }
                        }
                        val results = PdfTools.extractRangesBatch(
                            input, parts, isCancelled = { !jobAlive(job) }
                        )
                        if (!jobAlive(job)) return@Thread
                        for ((i, part) in parts.withIndex()) {
                            if (results[i]) created.add(part.first)
                            else failed++
                        }
                    }
                    1 -> {
                        val nText = runOnUiThreadBlocking { etSplitEvery?.text?.toString()?.trim() ?: "" }
                        val n = nText.toIntOrNull()
                        if (n == null || n < 1) {
                            safeUi { if (!jobAlive(job)) return@safeUi; splitRunning = false; btnSplitRef?.text = "Split"; toast("Type how many pages per file, e.g. 5") }
                            return@Thread
                        }
                        // v0.1.353: one parse for every part
                        // (390 pages every 5 = 78 parts, was
                        // 78 full parses).
                        val parts = mutableListOf<Triple<File, Int, Int>>()
                        var start = 1
                        while (start <= total) {
                            val end = minOf(
                                start.toLong() + n - 1, total.toLong()
                            ).toInt()
                            parts.add(
                                Triple(
                                    File(outDir, "femilaa_split_$start-$end.pdf"),
                                    start, end
                                )
                            )
                            start = end + 1
                        }
                        val results = PdfTools.extractRangesBatch(
                            input, parts, isCancelled = { !jobAlive(job) }
                        )
                        if (!jobAlive(job)) return@Thread
                        for ((i, part) in parts.withIndex()) {
                            if (results[i]) created.add(part.first)
                            else failed++
                        }
                    }
                    else -> {
                        // v0.1.151: an optional page list (e.g. 1,3,5)
                        // splits only those pages; empty = all pages.
                        val selText = runOnUiThreadBlocking { etSplitSingle?.text?.toString()?.trim() ?: "" }
                        if (selText.isEmpty()) {
                            // (P-M11): split returns the parts made
                            // so far — a failure part-way is partial,
                            // not empty.
                            val before = created.size
                            created.addAll(
                                PdfTools.split(
                                    input, outDir,
                                    isCancelled = { !jobAlive(job) }
                                )
                            )
                            failed += total - (created.size - before)
                        } else if (!isValidSplitSelection(selText, total)) {
                            // Bound every page/range by the real page
                            // count BEFORE parsing expands it — typing
                            // 1-999999999 must error, never hang/OOM.
                            safeUi { if (!jobAlive(job)) return@safeUi; splitRunning = false; btnSplitRef?.text = "Split"; toast("Pages must be within 1-$total, e.g. 1,3,5") }
                            return@Thread
                        } else {
                            // v0.1.358 (M1): parse with clamping
                            // (end > total clamps to total) and
                            // a bounded expansion.
                            val pages = parseClampedSelection(selText, total)
                            if (pages == null || pages.any { it < 1 || it > total }) {
                                safeUi { if (!jobAlive(job)) return@safeUi; splitRunning = false; btnSplitRef?.text = "Split"; toast("Type valid pages, e.g. 1,3,5") }
                                return@Thread
                            }
                            val parts = pages.sorted().map { page ->
                                Triple(
                                    File(outDir, "femilaa_page_$page.pdf"),
                                    page, page
                                )
                            }
                            val results = PdfTools.extractRangesBatch(
                                input, parts, isCancelled = { !jobAlive(job) }
                            )
                            if (!jobAlive(job)) return@Thread
                            for ((i, part) in parts.withIndex()) {
                                if (results[i]) created.add(part.first)
                                else failed++
                            }
                        }
                    }
                }
                safeUi {
                    // v0.1.364 (M1): a cancelled run's late
                    // callback must not free a NEW run's
                    // button/state — generation check FIRST,
                    // before any mutation. (Cancel/dismiss
                    // already reset the state they owned.)
                    if (!jobAlive(job)) return@safeUi
                    splitRunning = false
                    btnSplitRef?.text = "Split"
                    if (splitOverlay == null) return@safeUi
                    if (created.isEmpty()) {
                        toast("Split failed — check the file and try again")
                    } else {
                        // (P-H10): a partial split says so on the
                        // results screen instead of showing fewer
                        // files with no warning.
                        val warning = if (failed > 0) {
                            "Some parts could not be split — ${created.size} file(s) created, $failed failed"
                        } else ""
                        showSplitResults(created, warning)
                    }
                }
            } catch (_: Throwable) {
                safeUi {
                    if (!jobAlive(job)) return@safeUi
                    splitRunning = false
                    btnSplitRef?.text = "Split"
                    toast("Split failed — check the file and try again")
                }
            }
        }.start()
    }

    /** Reads a value on the UI thread from a background thread. */
    /** Post [block] to the UI thread ONLY if this activity is still
     *  alive (v0.1.260, audit H13). PDF work runs on background
     *  Threads that keep going after the user leaves (Back) — without
     *  this guard their UI callbacks (dialogs, result screens, toasts)
     *  touch a destroyed activity and crash. All 102 runOnUiThread
     *  call sites in this file go through here (the one inside
     *  runOnUiThreadBlocking deliberately keeps the real
     *  runOnUiThread, so its latch always counts down); the check
     *  runs both before posting and inside the Runnable (destroy
     *  can happen between the two). */
    private fun safeUi(block: () -> Unit) {
        if (isDestroyed || isFinishing) return
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            block()
        }
    }

    private fun runOnUiThreadBlocking(block: () -> String): String {
        // v0.1.260 (audit H13): if the activity is already gone,
        // don't wait — the UI block can never run, so return ""
        // at once instead of hanging on the latch forever. This
        // uses the real runOnUiThread (not safeUi): the Runnable
        // always posts, so the latch always counts down and the
        // caller never hangs; reading a stale EditText value on a
        // destroyed activity is harmless.
        if (isDestroyed || isFinishing) return ""
        var result = ""
        val latch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            result = block()
            latch.countDown()
        }
        latch.await()
        return result
    }

    /** Split RESULTS (v0.1.150): every created file with its size
     * and a View button, plus Save all + Back + Done.
     * v0.1.193: tap a row to select it (checkmark + blue border,
     * multiple select) — "Save Selected" saves only the ticked
     * files, "Save all" saves every file. View opens through
     * FileProvider and never saves. */
    private fun showSplitResults(files: List<File>, warning: String = "") {
        val root = splitOverlay as? LinearLayout ?: return
        root.removeAllViews()
        splitResultFiles = files.toMutableList()
        splitResultSelected = mutableSetOf()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissSplitOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Split result"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        val countLine = TextView(this).apply {
            text = "${files.size} file(s) created"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(countLine)
        // (P-H10): a partial split warns here, under the count.
        if (warning.isNotBlank()) {
            val warnLine = TextView(this).apply {
                text = warning
                textSize = 13f
                setTextColor(AppTheme.text(Color.parseColor("#B45309")))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            root.addView(warnLine)
        }

        val scroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
            clipToPadding = false
            setPadding(0, 0, 0, dp(8))
        }
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        for ((i, file) in files.withIndex()) {
            listBox.addView(buildSplitResultRow(file, i))
        }
        scroll.addView(listBox)
        root.addView(scroll)

        val btnSaveSelected = MaterialButton(this).apply {
            text = "Save Selected"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(12) }
            setOnClickListener { saveSplitSelected() }
        }
        styleFilledButton(btnSaveSelected)
        root.addView(btnSaveSelected)

        val btnSaveAll = MaterialButton(this).apply {
            text = "Save all"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(8) }
            setOnClickListener { saveSplitAll() }
        }
        styleOutlineButton(btnSaveAll)
        root.addView(btnSaveAll)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnBack = MaterialButton(this).apply {
            text = "Back"
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val input = splitInput
                if (input != null) showSplitOptions(input, splitPageCount)
                else attemptLeavePdf { dismissSplitOverlay() }
            }
        }
        styleOutlineButton(btnBack)
        val btnDone = MaterialButton(this).apply {
            text = "Done"
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { dismissSplitOverlay() }
        }
        styleFilledButton(btnDone)
        bottomRow.addView(btnBack)
        bottomRow.addView(btnDone)
        root.addView(bottomRow)
    }

    /** v0.1.193: paint a Split result row for its selection state
     * (blue border + check badge when selected). The check badge
     * is child 2 of the row (left=0, View pill=1). */
    private fun paintSplitResultRow(row: LinearLayout, selected: Boolean) {
        val density = resources.displayMetrics.density
        row.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f * density
            if (selected) {
                setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                setStroke((2 * density).toInt(), getColor(R.color.femilaa_blue))
            } else {
                setColor(AppTheme.bg(Color.WHITE))
                setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
        }
        (row.getChildAt(2) as? TextView)?.visibility =
            if (selected) View.VISIBLE else View.GONE
    }

    private fun buildSplitResultRow(file: File, index: Int): LinearLayout {
        val density = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
        }
        row.setOnClickListener {
            if (splitResultSelected.contains(index)) splitResultSelected.remove(index)
            else splitResultSelected.add(index)
            paintSplitResultRow(row, splitResultSelected.contains(index))
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvName = TextView(this).apply {
            text = file.name
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val tvSize = TextView(this).apply {
            text = FileUtils.formatSize(file.length())
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        left.addView(tvName)
        left.addView(tvSize)
        row.addView(left)
        row.addView(viewPillButton { viewPdf(file) })
        val check = TextView(this).apply {
            text = "✓"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.femilaa_blue))
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(8) }
        }
        row.addView(check)
        return row
    }

    /** v0.1.193: save only the ticked Split results. */
    private fun saveSplitSelected() {
        // (P-M15): double-tap guard.
        if (savingSplit) return
        if (splitResultSelected.isEmpty()) {
            toast("Tap a file to select it first")
            return
        }
        val chosen = splitResultSelected.sorted().mapNotNull { splitResultFiles.getOrNull(it) }
        if (chosen.isEmpty()) {
            toast("Tap a file to select it first")
            return
        }
        savingSplit = true
        Thread {
            try {
                var saved = 0
                for (file in chosen) {
                    if (publishPdfUri(file) != null) saved++
                }
                safeUi {
                    savingSplit = false
                    if (saved > 0) {
                        // (P-H10): a partial save says how many
                        // failed instead of reporting clean success.
                        val failed = chosen.size - saved
                        dismissSplitOverlay()
                        toast(
                            if (failed > 0) "Saved $saved of ${chosen.size} file(s) — $failed failed"
                            else "Done — $saved file(s) saved to Documents/Femilaa"
                        )
                    } else {
                        toast("Save failed — try again")
                    }
                }
            } catch (_: Throwable) {
                safeUi { savingSplit = false; toast("Save failed — try again") }
            }
        }.start()
    }

    private fun saveSplitAll() {
        // (P-M15): double-tap guard (shared with Save Selected).
        if (savingSplit) return
        if (splitResultFiles.isEmpty()) {
            toast("Nothing to save")
            return
        }
        savingSplit = true
        Thread {
            try {
                var saved = 0
                for (file in splitResultFiles) {
                    if (publishPdfUri(file) != null) saved++
                }
                safeUi {
                    savingSplit = false
                    if (saved > 0) {
                        // (P-H10): a partial save says how many
                        // failed instead of reporting clean success.
                        val failed = splitResultFiles.size - saved
                        dismissSplitOverlay()
                        toast(
                            if (failed > 0) "Saved $saved of ${splitResultFiles.size} file(s) — $failed failed"
                            else "Done — $saved file(s) saved to Documents/Femilaa"
                        )
                    } else {
                        toast("Save failed — try again")
                    }
                }
            } catch (_: Throwable) {
                safeUi { savingSplit = false; toast("Save failed — try again") }
            }
        }.start()
    }

    private fun dismissSplitOverlay() {
        val overlay = splitOverlay ?: return
        // (P-H3/P-M6a/P-M1): same as dismissGenericOverlay.
        cancelPdfJobs()
        releaseToolInputs()
        currentToolKey = null
        currentToolInput = null
        findViewById<ViewGroup>(android.R.id.content).removeView(overlay)
        splitOverlay = null
        var splitCacheMoveFailed = false
        for (f in splitResultFiles) {
            // v0.1.257 (global unsaved -> Cache rule): an unsaved
            // split result goes to Cache, it is NOT deleted.
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) splitCacheMoveFailed = true
            }
        }
        if (splitCacheMoveFailed) toast("Couldn't move an unsaved file to Cache")
        splitResultFiles = mutableListOf()
        etSplitRange = null
        etSplitEvery = null
        etSplitSingle = null
        btnSplitRef = null
        splitRunning = false
        splitInput = null
        splitPageCount = 0
        ivSplitPreview = null
        splitPreviewBitmap?.recycle()
        splitPreviewBitmap = null
    }

    private fun compressPdf() {
        pickPdfThen { input ->
            showLosslessScreen(input)
        }
    }

    /**
     * Lossless Compress — FULL tool screen (v0.1.151, Fix #6):
     * the old version showed the result in a popup over the menu
     * and stopped there ("menu ulayae pogala"). Now the flow goes
     * INSIDE the tool screen: preview + full explanation + file
     * info, then compress, then the CENTER result card in the same
     * screen. The compress itself is now REAL (v0.1.151, Fix #4).
     */
    private fun showLosslessScreen(input: File) {
        if (losslessOverlay != null) return
        trackToolInput(input)
        currentToolKey = "lossless"
        currentToolInput = input
        losslessResultFile = null
        losslessPreviewBitmap = null
        val before = input.length()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_surface))
            setPadding(dp(16), statusBarHeightPx() + dp(16), dp(16), dp(16))
            // 2026-12-07: bottom bar above the nav bar
            // (3-button nav is tall — see StatusBar doc).
            StatusBar.applyNavigationBarBottomPadding(this, dp(16))
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissLosslessOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Lossless Compress"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        val fileLine = TextView(this).apply {
            text = "${input.name} • ${FileUtils.formatSize(before)}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(fileLine)

        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(12) }
        }
        root.addView(preview)

        val explain = TextView(this).apply {
            text = "Lossless Compress squeezes out wasted space without touching quality — no image is re-compressed, every pixel stays exactly the same."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(explain)

        // The CENTER result card lives here (filled in once the
        // compress finishes) — preview + explanation first, then
        // compress, exactly as the user asked.
        val resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
        }
        val tvStatus = TextView(this).apply {
            text = "Compressing…"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        resultBox.addView(tvStatus)
        root.addView(resultBox)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val btnBack = MaterialButton(this).apply {
            text = "Back"
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { attemptLeavePdf { dismissLosslessOverlay() } }
        }
        styleOutlineButton(btnBack)
        val btnDone = MaterialButton(this).apply {
            text = "Done"
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { dismissLosslessOverlay() }
        }
        styleOutlineButton(btnDone)
        bottomRow.addView(btnBack)
        bottomRow.addView(btnDone)
        root.addView(bottomRow)

        findViewById<ViewGroup>(android.R.id.content).addView(root)
        losslessOverlay = root

        // (P-H3): an abandoned Lossless job must not paint its
        // result card after the user left.
        val job = startPdfJob()
        val losslessCancelled = AtomicBoolean(false)
        // Lossless has no real page progress (stream walk), so
        // the delayed card is honestly indeterminate.
        val losslessProgress = startDelayedPdfProgress(
            job, losslessCancelled, indeterminate = true
        ) {
            tvStatus.text = "Cancelled — your original file is safe"
            toast("Compress cancelled")
        }
        Thread {
            try {
                val thumb = PdfTools.renderFirstPageThumb(input, 480)
                val pages = PdfTools.pageInfo(input, 0)?.first
                val out = File(hakunaaCacheDir(), "femilaa_compressed_${System.currentTimeMillis()}.pdf")
                val savedBytes = PdfTools.compressLossless(input, out) {
                    losslessCancelled.get()
                }
                finishPdfProgress(losslessProgress)
                safeUi {
                    if (!jobAlive(job) || losslessOverlay == null) return@safeUi
                    if (losslessCancelled.get() || savedBytes == -2L) {
                        resultBox.removeAllViews()
                        tvStatus.text = "Cancelled — your original file is safe"
                        resultBox.addView(tvStatus)
                        return@safeUi
                    }
                    if (thumb != null) {
                        losslessPreviewBitmap = thumb
                        preview.setImageBitmap(thumb)
                    }
                    if (pages != null) {
                        fileLine.text = "${input.name} • ${FileUtils.formatSize(before)} • $pages page(s)"
                    }
                    resultBox.removeAllViews()
                    when {
                        savedBytes > 0 -> {
                            losslessResultFile = out
                            resultBox.addView(buildLosslessResultCard(out, before))
                        }
                        savedBytes == 0L -> {
                            // v0.1.154, Fix #30: explain WHY nothing
                            // could be saved. compressLossless found
                            // no unfiltered streams to pack and the
                            // metadata strip saved nothing — this PDF
                            // really is already fully compressed, so
                            // the result is honest, not a shrug.
                            // Fix #31: one tap takes the same file
                            // straight to Smart Compress.
                            val alreadyBox = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                gravity = Gravity.CENTER
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                )
                            }
                            val tvTitle = TextView(this).apply {
                                text = "Already optimized"
                                textSize = 17f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                                setTextColor(getColor(R.color.femilaa_text))
                                gravity = Gravity.CENTER
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                )
                            }
                            alreadyBox.addView(tvTitle)
                            val tvWhy = TextView(this).apply {
                                // (P-M9): the old wording asserted
                                // three specific reasons that were
                                // never proven — a 0-byte saving can
                                // also be re-save overhead beating a
                                // real saving. Say only what is known.
                                text = "Lossless checked this PDF and found nothing more it could squeeze without losing quality:"
                                textSize = 13f
                                setTextColor(getColor(R.color.femilaa_text_secondary))
                                gravity = Gravity.CENTER
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                ).apply { topMargin = dp(10) }
                            }
                            alreadyBox.addView(tvWhy)
                            val tvBullets = TextView(this).apply {
                                text = "• Nothing more could be squeezed losslessly"
                                textSize = 13f
                                setTextColor(getColor(R.color.femilaa_text))
                                gravity = Gravity.START
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                ).apply {
                                    gravity = Gravity.CENTER_HORIZONTAL
                                    topMargin = dp(8)
                                }
                            }
                            alreadyBox.addView(tvBullets)
                            val btnTrySmart = MaterialButton(this).apply {
                                text = "Try with Smart Compress"
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
                                ).apply { topMargin = dp(20) }
                                setOnClickListener {
                                    dismissLosslessOverlay()
                                    showSmartResults(input)
                                }
                            }
                            styleFilledButton(btnTrySmart)
                            alreadyBox.addView(btnTrySmart)
                            resultBox.addView(alreadyBox)
                        }
                        else -> {
                            tvStatus.text = "Compress failed — check the file and try again"
                            resultBox.addView(tvStatus)
                        }
                    }
                }
            } catch (_: Throwable) {
                finishPdfProgress(losslessProgress)
                safeUi {
                    if (losslessCancelled.get()) return@safeUi
                    if (jobAlive(job) && losslessOverlay != null) {
                        resultBox.removeAllViews()
                        tvStatus.text = "Compress failed — check the file and try again"
                        resultBox.addView(tvStatus)
                    }
                }
            }
        }.start()
    }

    /** The CENTER result card for the Lossless screen: result with
     * a View button, a Save button below it. */
    private fun buildLosslessResultCard(result: File, before: Long): LinearLayout {
        val after = result.length()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val resultRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                setStroke(dp(1), getColor(R.color.femilaa_blue))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val resultText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvResult = TextView(this).apply {
            text = "${FileUtils.formatSize(before)} → ${FileUtils.formatSize(after)}"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val tvSaved = TextView(this).apply {
            text = "saved ${FileUtils.savedPercent(before, after)} • quality 100% the same"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        resultText.addView(tvResult)
        resultText.addView(tvSaved)
        resultRow.addView(resultText)
        resultRow.addView(viewPillButton { viewPdf(result) })
        card.addView(resultRow)
        // (P-M3): double-tap guard, like the other saves — every
        // tap used to start a fresh save Thread. Cleared on every
        // completion path; on success the card is dismissed anyway.
        var savingLossless = false
        val btnSave = MaterialButton(this).apply {
            text = "Save"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(16) }
            setOnClickListener {
                if (savingLossless) return@setOnClickListener
                savingLossless = true
                Thread {
                    try {
                        val savedUri = publishPdfUri(result)
                        safeUi {
                            savingLossless = false
                            if (savedUri != null && losslessOverlay == null) {
                                toast("Saved to Documents/Femilaa")
                            } else if (savedUri != null) {
                                dismissLosslessOverlay()
                                showSavedPdfDialog(result, savedUri)
                            } else {
                                toast("Save failed — try again")
                            }
                        }
                    } catch (_: Throwable) {
                        safeUi { savingLossless = false; toast("Save failed — try again") }
                    }
                }.start()
            }
        }
        styleFilledButton(btnSave)
        card.addView(btnSave)
        return card
    }

    private fun dismissLosslessOverlay() {
        val overlay = losslessOverlay ?: return
        cancelActivePdfProgress()
        // (P-H3/P-M6a/P-M1): same as dismissGenericOverlay.
        cancelPdfJobs()
        releaseToolInputs()
        currentToolKey = null
        currentToolInput = null
        findViewById<ViewGroup>(android.R.id.content).removeView(overlay)
        losslessOverlay = null
        losslessPreviewBitmap?.recycle()
        losslessPreviewBitmap = null
        losslessResultFile?.let { f ->
            // v0.1.257 (global unsaved -> Cache rule): an unsaved
            // Lossless result goes to Cache, it is NOT deleted.
            if (!publishedUris.containsKey(f)) {
                if (!moveUnsavedToCacheOrWarn(f)) {
                    toast("Couldn't move an unsaved file to Cache")
                }
            }
        }
        losslessResultFile = null
    }

    private fun compressSmartPdf() {
        pickPdfThen { input ->
            showSmartResults(input)
        }
    }

    private fun rotatePdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showRotateScreen(input, info.first)
                }
            }.start()
        }
    }

    // Rotate PDF — in-screen (v0.1.153, priority #1): the old flow
    // was a plain "Rotate by" choice dialog over the menu.
    // Rotate PDF — REDESIGNED in v0.1.258 (user 2026-12-04 09:09 IST:
    // "Rotate PDF functionality sari ila... professional apps refer
    // pani Redesign pananum complete aa" + approved mockups
    // rotate-redesign-v3.png + rotate-allpages-v1.png, "Yess good."
    // / "Yahh okk."). ONE screen, segmented control at top:
    // All pages | Every single page (user: "2 Option.. All pages..
    // And every single page nu. Idhu choose pana.. Nee kotutha
    // mari varalam."). All pages = live preview of page 1 +
    // Rotate left/right (tap accumulates 90 deg). Every single
    // page = grid of thumbnails, each with its own left/right
    // buttons + rotation badge, plus Rotate all left/right.
    // Per-page rotations apply in ONE pass via
    // PdfTools.rotatePages (new in v0.1.258).
    // ------------------------------------------------------------------
    private fun showRotateScreen(input: File, total: Int) {
        trackToolInput(input)
        currentToolKey = "rotate"
        currentToolInput = input
        var mode = 0 // 0 all pages, 1 every single page
        var allDegrees = 0
        val pageRotations = IntArray(total) { 0 }
        val root = newToolOverlay("Rotate PDF")
        // v0.1.353 (big-PDF): one parsed document for the
        // preview + every grid thumbnail (was a full parse
        // per cell, thread per bind).
        val rotateSession = registerThumbSession()
        root.addView(toolFileLine("${input.name} • $total page(s)"))

        // ---- segmented control: All pages | Every single page ----
        val segBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(12) }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun segButton(text: String): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                setPadding(dp(8), 0, dp(8), 0)
                isClickable = true
                isFocusable = true
            }
        }
        val segAll = segButton("All pages")
        val segSingle = segButton("Every single page")
        segBar.addView(segAll)
        segBar.addView(segSingle)
        root.addView(segBar)

        // ---- ALL pages area ----
        val allBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(allBox)
        val preview = toolPreviewBox()
        allBox.addView(preview)
        // Rotation badge under the preview (0 deg = hidden).
        val allBadge = TextView(this).apply {
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 13f * resources.displayMetrics.density
                setColor(getColor(R.color.femilaa_blue))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)
            ).apply { topMargin = dp(8); gravity = Gravity.CENTER_HORIZONTAL }
            setPadding(dp(12), 0, dp(12), 0)
        }
        allBox.addView(allBadge)
        allBox.addView(toolExplain("Every page turns together. Tap a button to turn all $total pages 90° in that direction."))
        // Live preview — page 1 rotated by allDegrees.
        var pageBitmap: Bitmap? = null
        var rotatedBitmap: Bitmap? = null
        var renderedPage = -1
        // (P-M6): preview-rotation generation — an in-flight worker
        // rotation that lands after a newer tap (or a new page
        // render) is discarded + recycled, never attached.
        var previewGen = 0
        fun refreshRotatePreview() {
            val src = pageBitmap ?: return
            // A newer call invalidates any rotation still running.
            val gen = ++previewGen
            if (allDegrees == 0) {
                rotatedBitmap?.let {
                    genericOverlayBitmaps.remove(it)
                    try { it.recycle() } catch (_: Throwable) { }
                }
                rotatedBitmap = null
                preview.setImageBitmap(src)
                allBadge.visibility = View.GONE
                return
            }
            val deg = allDegrees
            Thread {
                try {
                    val m = Matrix()
                    m.postRotate(deg.toFloat())
                    val rb = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                    safeUi {
                        if (gen != previewGen || genericOverlay == null || pageBitmap !== src) {
                            // Stale — a newer tap or render won; the
                            // bitmap is not displayed, recycle it.
                            try { rb.recycle() } catch (_: Throwable) { }
                            return@safeUi
                        }
                        rotatedBitmap?.let {
                            genericOverlayBitmaps.remove(it)
                            try { it.recycle() } catch (_: Throwable) { }
                        }
                        rotatedBitmap = rb
                        genericOverlayBitmaps.add(rb)
                        preview.setImageBitmap(rb)
                        allBadge.text = "$deg°"
                        allBadge.visibility = View.VISIBLE
                    }
                } catch (_: Throwable) { }
            }.start()
        }
        fun renderRotatePage(index: Int) {
            if (index == renderedPage) return
            renderedPage = index
            // (L-3): capture the overlay instance at load start.
            val overlayAtStart = genericOverlay
            Thread {
                try {
                    val bmp = rotateSession.render(input, index, 720)
                    safeUi {
                        if (bmp != null && genericOverlay != null && genericOverlay === overlayAtStart) {
                            pageBitmap?.let {
                                genericOverlayBitmaps.remove(it)
                                try { it.recycle() } catch (_: Throwable) { }
                            }
                            pageBitmap = bmp
                            genericOverlayBitmaps.add(bmp)
                            refreshRotatePreview()
                        } else if (bmp != null) {
                            // v0.1.260 (audit L-P7): the overlay is
                            // gone — recycle instead of dropping it.
                            try { bmp.recycle() } catch (_: Throwable) { }
                        }
                    }
                } catch (_: Throwable) { }
            }.start()
        }
        renderRotatePage(0)
        val allBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnAllLeft = popupPillButton("↺  Rotate left", false) {
            allDegrees = ((allDegrees - 90) % 360 + 360) % 360
            refreshRotatePreview()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        }
        val btnAllRight = popupPillButton("↻  Rotate right", false) {
            allDegrees = (allDegrees + 90) % 360
            refreshRotatePreview()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(6) }
        }
        allBtnRow.addView(btnAllLeft)
        allBtnRow.addView(btnAllRight)
        allBox.addView(allBtnRow)

        // ---- EVERY SINGLE PAGE area (grid) ----
        val perBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(perBox)
        perBox.addView(toolSectionLabel("Rotate all pages"))
        val perAllRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        // Thumbnails: base (upright) + shown (rotated copy when
        // that page has a rotation). Both tracked in
        // genericOverlayBitmaps so dismiss recycles them.
        val thumbBase = arrayOfNulls<Bitmap>(total)
        val thumbShown = arrayOfNulls<Bitmap>(total)
        // v0.1.260 (audit L-P8): pages already being rendered —
        // fast scrolling used to spawn a thread per bind for the
        // same page (the old dedupe only ran later, on the UI
        // thread). Only one render per page at a time now.
        val thumbRendering = mutableSetOf<Int>()
        var gridAdapter: RecyclerView.Adapter<*>? = null
        // v0.1.353: visible cells (worker wanted-check),
        // which rotation each shown thumb reflects, and a
        // bounded cache order (60 bases max — scrolling 390
        // pages used to keep every thumb forever).
        val thumbVisible: MutableSet<Int> =
            Collections.synchronizedSet(mutableSetOf<Int>())
        val thumbShownDeg = IntArray(total) { -1 }
        val thumbCacheOrder = mutableListOf<Int>()
        fun rotateThumb(src: Bitmap, deg: Int): Bitmap {
            if (deg == 0) return src
            val m = Matrix()
            m.postRotate(deg.toFloat())
            return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        }
        // (P-M6): per-page rotation generations — a worker rotation
        // that lands after a newer tap for the same page is discarded
        // + recycled, never attached to a newer state.
        val rotateGens = IntArray(total) { 0 }
        /** Make thumbShown[idx] match pageRotations[idx]
         *  (async rotate off the UI thread, generation-guarded). */
        fun refreshShownThumb(idx: Int) {
            val base = thumbBase[idx] ?: return
            val deg = pageRotations[idx]
            if (thumbShownDeg[idx] == deg && thumbShown[idx] != null) return
            if (deg == 0) {
                val old = thumbShown[idx]
                if (old != null && old != base) {
                    genericOverlayBitmaps.remove(old)
                    try { old.recycle() } catch (_: Throwable) { }
                }
                thumbShown[idx] = base
                thumbShownDeg[idx] = 0
                gridAdapter?.notifyItemChanged(idx)
                return
            }
            val gen = ++rotateGens[idx]
            Thread {
                try {
                    val shown = rotateThumb(base, deg)
                    safeUi {
                        if (gen != rotateGens[idx] || genericOverlay == null ||
                            thumbBase[idx] !== base
                        ) {
                            try { shown.recycle() } catch (_: Throwable) { }
                            return@safeUi
                        }
                        val old = thumbShown[idx]
                        if (old != null && old != base) {
                            genericOverlayBitmaps.remove(old)
                            try { old.recycle() } catch (_: Throwable) { }
                        }
                        thumbShown[idx] = shown
                        thumbShownDeg[idx] = deg
                        genericOverlayBitmaps.add(shown)
                        gridAdapter?.notifyItemChanged(idx)
                    }
                } catch (_: Throwable) { }
            }.start()
        }
        fun setPageRotation(idx: Int, delta: Int) {
            // C-2 (2026-12-06): a tap on a detached/recycled
            // holder used to index pageRotations out of bounds
            // and crash the UI thread — ignore it.
            if (idx !in pageRotations.indices) return
            pageRotations[idx] = ((pageRotations[idx] + delta) % 360 + 360) % 360
            if (thumbBase[idx] == null) {
                // No thumb yet — badge updates, thumb rotates
                // when it renders (deliver path below).
                gridAdapter?.notifyItemChanged(idx)
                return
            }
            refreshShownThumb(idx)
        }
        // v0.1.353: All left/right on 390 pages used to call
        // setPageRotation per page — 390 notifyItemChanged +
        // a rotate thread per cached thumb. Now: update every
        // rotation, ONE grid refresh, re-rotate only visible
        // thumbs; off-screen thumbs fix themselves on bind
        // (thumbShownDeg mismatch).
        fun rotateAllPages(delta: Int) {
            for (i in 0 until total) {
                pageRotations[i] =
                    ((pageRotations[i] + delta) % 360 + 360) % 360
            }
            gridAdapter?.notifyDataSetChanged()
            val visibleCopy = synchronized(thumbVisible) {
                thumbVisible.toList()
            }
            for (i in visibleCopy) refreshShownThumb(i)
        }
        // v0.1.353: single worker, visible-first, one parse.
        val rotateThumbQueue = ThumbQueue<Int>(
            isWanted = { it in thumbVisible },
            render = { pos -> rotateSession.render(input, pos, 240) },
            onDrop = { pos -> safeUi { thumbRendering.remove(pos) } },
            deliver = { pos, bmp ->
                safeUi {
                    thumbRendering.remove(pos)
                    if (bmp != null && genericOverlay != null &&
                        !rotateSession.isClosed() && thumbBase[pos] == null
                    ) {
                        thumbBase[pos] = bmp
                        genericOverlayBitmaps.add(bmp)
                        thumbCacheOrder.remove(pos)
                        thumbCacheOrder.add(pos)
                        while (thumbCacheOrder.size > 60) {
                            val eldest = thumbCacheOrder
                                .firstOrNull { it !in thumbVisible }
                                ?: break
                            thumbCacheOrder.remove(eldest)
                            val oldBase = thumbBase[eldest]
                            val oldShown = thumbShown[eldest]
                            thumbBase[eldest] = null
                            thumbShown[eldest] = null
                            thumbShownDeg[eldest] = -1
                            if (oldShown != null && oldShown !== oldBase) {
                                genericOverlayBitmaps.remove(oldShown)
                                try { oldShown.recycle() } catch (_: Throwable) { }
                            }
                            if (oldBase != null) {
                                genericOverlayBitmaps.remove(oldBase)
                                try { oldBase.recycle() } catch (_: Throwable) { }
                            }
                        }
                        if (pageRotations[pos] == 0) {
                            thumbShown[pos] = bmp
                            thumbShownDeg[pos] = 0
                            gridAdapter?.notifyItemChanged(pos)
                        } else {
                            refreshShownThumb(pos)
                        }
                    } else {
                        try { bmp?.recycle() } catch (_: Throwable) { }
                    }
                }
            }
        )
        val btnPerAllLeft = popupPillButton("↺  All left", false) {
            rotateAllPages(-90)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) }
        }
        val btnPerAllRight = popupPillButton("↻  All right", false) {
            rotateAllPages(90)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) }
        }
        perAllRow.addView(btnPerAllLeft)
        perAllRow.addView(btnPerAllRight)
        perBox.addView(perAllRow)
        // Page grid — 3 columns, each card: thumbnail + left/right
        // buttons + Page N + rotation badge.
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PdfToolsActivity, 3)
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        perBox.addView(grid)
        class RotateVH(
            val card: LinearLayout,
            val iv: ImageView,
            val badge: TextView,
            val tvPage: TextView
        ) : RecyclerView.ViewHolder(card) {
            var page: Int = -1
        }
        gridAdapter = object : RecyclerView.Adapter<RotateVH>() {
            override fun getItemCount(): Int = total
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RotateVH {
                val card = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
                    }
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                val thumbWrap = FrameLayout(parent.context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(112)
                    )
                }
                val iv = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val badge = TextView(parent.context).apply {
                    textSize = 11f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 9f * resources.displayMetrics.density
                        setColor(getColor(R.color.femilaa_blue))
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, dp(18)
                    ).apply { gravity = Gravity.TOP or Gravity.END; setMargins(0, dp(4), dp(4), 0) }
                    setPadding(dp(7), 0, dp(7), 0)
                }
                thumbWrap.addView(iv)
                thumbWrap.addView(badge)
                card.addView(thumbWrap)
                val btnRow = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                fun miniRotateBtn(text: String): TextView {
                    return TextView(parent.context).apply {
                        this.text = text
                        textSize = 17f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        gravity = Gravity.CENTER
                        setTextColor(getColor(R.color.femilaa_text))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = 10f * resources.displayMetrics.density
                            setColor(AppTheme.bg(Color.WHITE))
                            setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                        }
                        layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
                        isClickable = true
                        isFocusable = true
                    }
                }
                val btnLeft = miniRotateBtn("↺").apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4)
                }
                val btnRight = miniRotateBtn("↻").apply {
                    (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
                }
                btnRow.addView(btnLeft)
                btnRow.addView(btnRight)
                card.addView(btnRow)
                val tvPage = TextView(parent.context).apply {
                    textSize = 13f
                    setTextColor(getColor(R.color.femilaa_text_secondary))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
                card.addView(tvPage)
                val holder = RotateVH(card, iv, badge, tvPage)
                // C-2 (2026-12-06): NO_POSITION guard — the
                // neighbouring adapters already do this; Rotate
                // was the outlier. setPageRotation guards too.
                btnLeft.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) setPageRotation(pos, -90)
                }
                btnRight.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) setPageRotation(pos, 90)
                }
                return holder
            }
            override fun onBindViewHolder(holder: RotateVH, position: Int) {
                holder.page = position
                thumbVisible.add(position)
                holder.tvPage.text = "Page ${position + 1}"
                val deg = pageRotations[position]
                holder.badge.visibility = if (deg == 0) View.GONE else View.VISIBLE
                if (deg != 0) holder.badge.text = "$deg°"
                val shown = thumbShown[position]
                if (shown != null && thumbShownDeg[position] == deg) {
                    holder.iv.setImageBitmap(shown)
                } else if (thumbBase[position] != null) {
                    // Cached base, stale rotation (bulk rotate):
                    // show what we have, fix async.
                    holder.iv.setImageBitmap(shown ?: thumbBase[position])
                    refreshShownThumb(position)
                } else {
                    holder.iv.setImageBitmap(null)
                    if (thumbRendering.add(position)) {
                        rotateThumbQueue.enqueue(position)
                    }
                }
            }
            override fun onViewRecycled(holder: RotateVH) {
                if (holder.page >= 0) thumbVisible.remove(holder.page)
                holder.page = -1
                super.onViewRecycled(holder)
            }
        }
        grid.adapter = gridAdapter

        // ---- mode switching ----
        fun paintSeg() {
            val selBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 11f * resources.displayMetrics.density
                setColor(getColor(R.color.femilaa_blue))
            }
            val clearBg = ColorDrawable(Color.TRANSPARENT)
            segAll.background = if (mode == 0) selBg else clearBg
            segSingle.background = if (mode == 1) selBg else clearBg
            segAll.setTextColor(if (mode == 0) Color.WHITE else getColor(R.color.femilaa_text))
            segSingle.setTextColor(if (mode == 1) Color.WHITE else getColor(R.color.femilaa_text))
            allBox.visibility = if (mode == 0) View.VISIBLE else View.GONE
            perBox.visibility = if (mode == 1) View.VISIBLE else View.GONE
        }
        segAll.setOnClickListener { mode = 0; paintSeg() }
        segSingle.setOnClickListener { mode = 1; paintSeg() }
        paintSeg()

        val status = toolStatusLine("")
        root.addView(status)
        // (P-M3): run guard for both Rotate branches — a double-tap
        // used to start two jobs, last finisher wins. Validation
        // runs BEFORE the flag is set; the flag is cleared first
        // thing in every completion callback, so a failed rotate
        // never leaves the button stuck.
        var rotateRunning = false
        root.addView(toolBottomRow("Rotate") {
            if (rotateRunning) return@toolBottomRow
            if (mode == 0) {
                if (allDegrees == 0) {
                    status.text = "Tap Rotate left or right first"
                    return@toolBottomRow
                }
                rotateRunning = true
                status.text = "Rotating all pages by $allDegrees°…"
                val job = startPdfJob()
                Thread {
                    try {
                        val out = File(hakunaaCacheDir(), "femilaa_rotated_${System.currentTimeMillis()}.pdf")
                        val ok = PdfTools.rotate(input, out, allDegrees, null)
                        safeUi {
                            rotateRunning = false
                            if (!jobAlive(job) || genericOverlay == null) return@safeUi
                            if (ok) {
                                // v0.1.193: NO direct save — preview /
                                // result screen first; only its Save
                                // button publishes.
                                showPdfResultScreen("Rotate PDF", out, total, "Rotated $allDegrees° • All pages")
                            } else {
                                status.text = "Rotate failed — check the file and try again"
                            }
                        }
                    } catch (_: Throwable) {
                        safeUi { rotateRunning = false; status.text = "Rotate failed — check the file and try again" }
                    }
                }.start()
            } else {
                val rotations = mutableMapOf<Int, Int>()
                for (i in 0 until total) {
                    if (pageRotations[i] != 0) rotations[i + 1] = pageRotations[i]
                }
                if (rotations.isEmpty()) {
                    status.text = "Tap ↺ or ↻ on a page first"
                    return@toolBottomRow
                }
                rotateRunning = true
                val count = rotations.size
                status.text = "Rotating $count page(s)…"
                val job = startPdfJob()
                Thread {
                    try {
                        val out = File(hakunaaCacheDir(), "femilaa_rotated_${System.currentTimeMillis()}.pdf")
                        val ok = PdfTools.rotatePages(input, out, rotations)
                        safeUi {
                            rotateRunning = false
                            if (!jobAlive(job) || genericOverlay == null) return@safeUi
                            if (ok) {
                                showPdfResultScreen("Rotate PDF", out, total, "Rotated $count page(s)")
                            } else {
                                status.text = "Rotate failed — check the file and try again"
                            }
                        }
                    } catch (_: Throwable) {
                        safeUi { rotateRunning = false; status.text = "Rotate failed — check the file and try again" }
                    }
                }.start()
            }
        })
    }

    private fun watermarkPdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showWatermarkScreen(input, info.first)
                }
            }.start()
        }
    }

    // Watermark — in-screen with professional options (v0.1.153,
    // Fix #28). The old flow was a plain "Watermark text" dialog
    // over the menu, stamping diagonally at a fixed size/colour.
    // Now: preview with a LIVE watermark overlay, text input,
    // position, opacity slider, size, colour, rotation and pages.
    private fun showWatermarkScreen(input: File, total: Int) {
        trackToolInput(input)
        currentToolKey = "watermark"
        currentToolInput = input
        var position = 0 // 0 diagonal centre, 1 centre, 2 top, 3 bottom
        var opacity = 0.35f
        var fontSize = 48f
        var colorRgb = 0xFFB4B4B4.toInt()
        var rotation = 45f
        val root = newToolOverlay("Watermark")
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        // Live preview: the page thumbnail with the watermark text
        // drawn over it, exactly as the options say.
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(12) }
        }
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        stage.addView(preview)
        val wmOverlay = TextView(this).apply {
            text = "CONFIDENTIAL"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(colorRgb)
            // v0.1.193: the PREVIEW overlay is always clearly
            // visible (0.85) — the actual stamp uses the user's
            // chosen opacity (default 35%).
            alpha = 0.85f
            rotation = rotation
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        }
        stage.addView(wmOverlay)
        root.addView(stage)
        loadToolPreview(preview, input)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)
        body.addView(toolSectionLabel("Watermark text"))
        val etWmText = EditText(this).apply {
            hint = "e.g. CONFIDENTIAL"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT
            background = inputBoxBackground()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // Live-preview refresh (declared before the watcher that
        // calls it; etWmText is already declared above).
        fun refreshOverlay() {
            wmOverlay.text = if (etWmText.text.toString().isBlank()) "CONFIDENTIAL" else etWmText.text.toString()
            wmOverlay.textSize = (fontSize * 0.42f).coerceIn(10f, 30f)
            wmOverlay.setTextColor(colorRgb)
            // v0.1.193: preview stays clearly visible (0.85) —
            // the stamp itself uses the chosen opacity.
            wmOverlay.alpha = 0.85f
            wmOverlay.rotation = rotation
            val params = wmOverlay.layoutParams as FrameLayout.LayoutParams
            params.gravity = when (position) {
                0, 1 -> Gravity.CENTER
                2 -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                else -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
            params.setMargins(dp(8), dp(8), dp(8), dp(8))
            wmOverlay.layoutParams = params
        }
        etWmText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) { refreshOverlay() }
        })
        body.addView(etWmText)
        body.addView(toolSectionLabel("Position"))
        body.addView(optionChipRow(listOf("Diagonal", "Centre", "Top", "Bottom"), 0) {
            position = it
            rotation = if (it == 0) 45f else 0f
            refreshOverlay()
        })
        body.addView(toolSectionLabel("Opacity"))
        val tvOpacity = TextView(this).apply {
            text = "35%"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        body.addView(tvOpacity)
        val seekOpacity = SeekBar(this).apply {
            max = 100
            progress = 35
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        seekOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                opacity = (progress.coerceIn(5, 100)) / 100f
                tvOpacity.text = "${progress.coerceIn(5, 100)}%"
                refreshOverlay()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        body.addView(seekOpacity)
        body.addView(toolSectionLabel("Font size"))
        val wmSizes = listOf(24f, 36f, 48f, 72f)
        body.addView(optionChipRow(listOf("24", "36", "48", "72"), 2) {
            fontSize = wmSizes[it]
            refreshOverlay()
        })
        body.addView(toolSectionLabel("Colour"))
        // v0.1.193: colours are ARGB — the old bare RGB values
        // had alpha 0x00, so the preview overlay text was fully
        // transparent (invisible). The stamp extracts r/g/b, so
        // the actual watermark colour is unchanged.
        val wmColors = listOf(
            0xFFB4B4B4.toInt(), 0xFF111827.toInt(), 0xFF00BFA5.toInt(),
            0xFFE85A46.toInt(), 0xFF508CDC.toInt()
        )
        body.addView(optionChipRow(listOf("Grey", "Black", "Teal", "Red", "Blue"), 0) {
            colorRgb = wmColors[it]
            refreshOverlay()
        })
        body.addView(toolSectionLabel("Rotation"))
        val wmRots = listOf(0f, 45f, -45f, 90f)
        body.addView(optionChipRow(listOf("0°", "45°", "-45°", "90°"), 1) {
            rotation = wmRots[it]
            refreshOverlay()
        })
        body.addView(toolSectionLabel("Pages"))
        val wmRangeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val etWmFrom = EditText(this).apply {
            hint = "From (1)"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            background = inputBoxBackground()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val etWmTo = EditText(this).apply {
            hint = "To ($total)"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            background = inputBoxBackground()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        wmRangeRow.addView(etWmFrom)
        wmRangeRow.addView(etWmTo)
        body.addView(wmRangeRow)
        val status = toolStatusLine("")
        body.addView(status)
        // (P-M3): run guard — see Rotate above.
        var watermarkRunning = false
        root.addView(toolBottomRow("Apply") {
            if (watermarkRunning) return@toolBottomRow
            val text = etWmText.text.toString().trim()
            if (text.isBlank()) {
                status.text = "Type a watermark text first"
                return@toolBottomRow
            }
            val from = etWmFrom.text.toString().trim().toIntOrNull() ?: 1
            val to = etWmTo.text.toString().trim().toIntOrNull() ?: total
            if (from < 1 || to > total || from > to) {
                status.text = "Check the page range"
                return@toolBottomRow
            }
            val opts = PdfTools.WatermarkOptions(
                position = position,
                opacity = opacity,
                fontSizePt = fontSize,
                colorRgb = colorRgb,
                rotationDeg = rotation,
                fromPage = from,
                toPage = to
            )
            watermarkRunning = true
            status.text = "Adding watermark…"
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_watermarked_${System.currentTimeMillis()}.pdf")
                    // (P-M8): the real stamped count, not the
                    // assumed range size (to - from + 1).
                    val stamped = PdfTools.watermark(input, out, text, opts)
                    safeUi {
                        watermarkRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (stamped > 0) {
                            // v0.1.193: NO direct save — preview /
                            // result screen first; only its Save
                            // button publishes.
                            showPdfResultScreen(
                                "Watermark", out, total,
                                "Watermark on $stamped page(s)"
                            )
                        } else {
                            status.text = "Watermark failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { watermarkRunning = false; if (jobAlive(job)) status.text = "Watermark failed — check the file and try again" }
                }
            }.start()
        })
        refreshOverlay()
    }


    private fun pageNumbersPdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showPageNumbersScreen(input, info.first, info.second, info.third)
                }
            }.start()
        }
    }

    // Page Numbers — in-screen with professional options (v0.1.153,
    // Fix #24). The old tool had NO screen at all (pick -> toast ->
    // save) and stamped from the mediaBox ignoring cropBox/rotation,
    // so on the user's PDFs the numbers landed outside the visible
    // area ("suthama work aagala"). PdfTools.pageNumbers is rewritten
    // to place from the cropBox, rotation-aware, with output
    // verification; this screen adds position, format, size, colour,
    // cover skip, start number and page range, plus a live preview
    // of how the number will look.
    // (P-H2): the paper aspect comes from the caller, which already
    // loaded pageInfo at pick time — the old code loaded the whole
    // document AGAIN synchronously on the UI thread here.
    private fun showPageNumbersScreen(input: File, total: Int, pageW: Float = 0f, pageH: Float = 0f) {
        trackToolInput(input)
        currentToolKey = "pagenumbers"
        currentToolInput = input
        var format = 2 // 0 "1", 1 "Page 1", 2 "Page 1 of 10"
        var vPos = 1 // 0 top, 1 bottom
        var hPos = 1 // 0 left, 1 centre, 2 right
        var fontSize = 12f
        // v0.1.193: 0xFF alpha — the old 0x111827 made the
        // mini-preview sample transparent (see Colour list below).
        var colorRgb = 0xFF111827.toInt()
        var skipCover = false
        var sampleStart = 1
        val root = newToolOverlay("Page Numbers")
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        // v0.1.258 (user 2026-12-04 09:01 IST: "Old yae ok than..
        // But top la Preview ilama Oru White paper la epdi varum
        // nu pani katuna better. Like bottom la enga varum.. Idha
        // lam." + approved mockup page-numbers-whitepaper-v1.png):
        // NO top PDF preview any more. The white paper below IS
        // the preview — a clean white sheet with the sample number
        // placed exactly where the options say, so it is obvious
        // where the number will print. All existing options stay.
        root.addView(toolExplain("Add page numbers to every page. The white paper below shows where the number will go."))
        // White paper preview: a page-shaped white sheet with the
        // sample number placed exactly where the option says.
        // (Was the grey 64dp mini-preview; now a real paper,
        // white with a light border + faint lines so it reads as
        // a page, not an empty box.)
        // v0.1.259 FIX (user 2026-12-04 09:36 IST, phone test:
        // "Page Number okk, but Mela Box crt aa ila.. Like A4 pdf
        // na adhuku yetha mari varanum la."): the paper was a
        // fixed MATCH_PARENT x 200dp box — a wide landscape
        // rectangle, wrong for a portrait A4 page. Now the paper
        // matches the REAL page's aspect ratio (from
        // PdfTools.pageInfo), 200dp wide, height = width x ratio
        // (A4 = 283dp), capped at 300dp tall, centred.
        // (P-H2): aspect from the already-known page size — no
        // document load on the UI thread.
        val pageRatio = if (pageW > 0f && pageH > 0f) pageH / pageW else 297f / 210f // A4 fallback
        var paperW = 200
        var paperH = (paperW * pageRatio).toInt()
        if (paperH > 300) {
            paperH = 300
            paperW = (paperH / pageRatio).toInt()
        }
        val miniPreview = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(Color.WHITE)
                setStroke(dp(1), AppTheme.border(Color.parseColor("#E2E8F0")))
            }
            layoutParams = LinearLayout.LayoutParams(
                dp(paperW), dp(paperH)
            ).apply { topMargin = dp(12); gravity = Gravity.CENTER_HORIZONTAL }
        }
        // Faint content lines, so the sheet reads as a page.
        // Added first, so the sample number draws on top.
        val paperLines = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(20), dp(18), dp(20), dp(18)) }
        }
        for (w in listOf(0.55f, 0.7f, 0.5f, 0.65f, 0.45f)) {
            paperLines.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#E2E8F0"))
                // v0.1.260 (audit L-P1): the old LayoutParams(0,
                // dp(6), w) gave width 0 — in a VERTICAL layout
                // weight distributes HEIGHT, so the lines never
                // rendered. A faint line is a fixed-height bar
                // whose WIDTH is the fraction of the paper.
                val lineW = ((paperW - 40) * w).toInt().coerceAtLeast(8)
                layoutParams = LinearLayout.LayoutParams(
                    dp(lineW), dp(6)
                ).apply { topMargin = dp(7) }
            })
        }
        miniPreview.addView(paperLines)
        val sample = TextView(this).apply {
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        miniPreview.addView(sample)
        root.addView(miniPreview)
        fun refreshSample() {
            // v0.1.364: preview carries the start offset too
            // (start 5 -> "Page 5 of 14" on 10 pages).
            sample.text = when (format) {
                0 -> "$sampleStart"
                1 -> "Page $sampleStart"
                else -> "Page $sampleStart of ${sampleStart + total - 1}"
            }
            sample.textSize = fontSize
            sample.setTextColor(colorRgb)
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = when (vPos * 3 + hPos) {
                    0 -> Gravity.TOP or Gravity.START
                    1 -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    2 -> Gravity.TOP or Gravity.END
                    3 -> Gravity.BOTTOM or Gravity.START
                    4 -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    else -> Gravity.BOTTOM or Gravity.END
                }
                setMargins(dp(14), dp(10), dp(14), dp(10))
            }
            sample.layoutParams = params
        }
        refreshSample()
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)
        body.addView(toolSectionLabel("Format"))
        body.addView(optionChipRow(listOf("1", "Page 1", "Page 1 of 10"), 2) {
            format = it
            refreshSample()
        })
        body.addView(toolSectionLabel("Position — top / bottom"))
        body.addView(optionChipRow(listOf("Top", "Bottom"), 1) {
            vPos = it
            refreshSample()
        })
        body.addView(toolSectionLabel("Position — left / centre / right"))
        body.addView(optionChipRow(listOf("Left", "Centre", "Right"), 1) {
            hPos = it
            refreshSample()
        })
        body.addView(toolSectionLabel("Font size"))
        val sizes = listOf(10f, 12f, 14f, 18f)
        body.addView(optionChipRow(listOf("10", "12", "14", "18"), 1) {
            fontSize = sizes[it]
            refreshSample()
        })
        body.addView(toolSectionLabel("Colour"))
        // v0.1.193: colours MUST carry the 0xFF alpha byte — the
        // old bare RGB values (0x111827, ...) are alpha 0x00, so
        // setTextColor made the live mini-preview sample fully
        // transparent (invisible). The stamp extracts r/g/b, so
        // the alpha byte does not change the stamped colour.
        val colors = listOf(0xFF111827.toInt(), 0xFF5B6472.toInt(), 0xFF00BFA5.toInt(), 0xFFE85A46.toInt(), 0xFF508CDC.toInt())
        body.addView(optionChipRow(listOf("Black", "Grey", "Teal", "Red", "Blue"), 0) {
            colorRgb = colors[it]
            refreshSample()
        })
        body.addView(toolSectionLabel("Cover page"))
        val skipChip = resizeChip("Skip first page (cover)", false) { }
        skipChip.setOnClickListener {
            skipCover = !skipCover
            paintChip(skipChip, skipCover)
        }
        body.addView(toolChipRow(listOf(skipChip)))
        body.addView(toolSectionLabel("Start number"))
        val etStart = EditText(this).apply {
            hint = "1"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            background = inputBoxBackground()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        etStart.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) { }
            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) { }
            override fun afterTextChanged(s: android.text.Editable?) {
                sampleStart = s?.toString()?.trim()?.toIntOrNull()
                    ?.takeIf { it >= 1 } ?: 1
                refreshSample()
            }
        })
        body.addView(etStart)
        body.addView(toolSectionLabel("Page range"))
        val rangeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val etFrom = EditText(this).apply {
            hint = "From (1)"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            background = inputBoxBackground()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val etTo = EditText(this).apply {
            hint = "To ($total)"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            background = inputBoxBackground()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        rangeRow.addView(etFrom)
        rangeRow.addView(etTo)
        body.addView(rangeRow)
        val status = toolStatusLine("")
        body.addView(status)
        // (P-M3): run guard — see Rotate above.
        var pageNumbersRunning = false
        root.addView(toolBottomRow("Apply") {
            if (pageNumbersRunning) return@toolBottomRow
            val start = etStart.text.toString().trim().toIntOrNull() ?: 1
            val from = etFrom.text.toString().trim().toIntOrNull() ?: 1
            val to = etTo.text.toString().trim().toIntOrNull() ?: total
            // v0.1.260 (audit L-P5): start 0 produced "Page 0
            // of 10" — page numbers start at 1.
            if (start < 1 || from < 1 || to > total || from > to) {
                status.text = "Check the start number and page range"
                return@toolBottomRow
            }
            val opts = PdfTools.PageNumberOptions(
                format = format,
                position = vPos * 3 + hPos,
                fontSizePt = fontSize,
                colorRgb = colorRgb,
                skipCover = skipCover,
                startNumber = start,
                fromPage = from,
                toPage = to
            )
            pageNumbersRunning = true
            status.text = "Adding page numbers…"
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_numbered_${System.currentTimeMillis()}.pdf")
                    val ok = PdfTools.pageNumbers(input, out, opts)
                    safeUi {
                        pageNumbersRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (ok) {
                            // v0.1.193: NO direct save — preview /
                            // result screen first; only its Save
                            // button publishes.
                            // v0.1.258: the 3-result screen (same
                            // professional design as Organize).
                            showPageNumbersResults(out, total)
                        } else {
                            status.text = "Page numbers failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { pageNumbersRunning = false; if (jobAlive(job)) status.text = "Page numbers failed — check the file and try again" }
                }
            }.start()
        })
    }


    private fun extractImagesPdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showExtractImagesScreen(input, info.first)
                }
            }.start()
        }
    }

    // Extract Images — in-screen (v0.1.153, priority #1): the old
    // flow did everything with just a toast, no screen at all.
    // Extract Images — REWORKED (v0.1.156, Fix #45): the v0.1.153
    // flow saved ALL images straight to Pictures on tap ("Done —
    // 13 image(s) saved"). Now the screen extracts on open, shows
    // every image as a thumbnail in a grid, the user ticks the
    // ones they want, and only the selected ones are saved —
    // same selection pattern as Image to PDF (Fix #20). After
    // save, the professional Saved dialog (not a toast).
    private fun showExtractImagesScreen(input: File, total: Int) {
        val root = newToolOverlay("Extract Images")
        trackToolInput(input)
        currentToolKey = "extract"
        currentToolInput = input
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        val preview = toolPreviewBox()
        root.addView(preview)
        loadToolPreview(preview, input)
        root.addView(toolExplain("Tick the images you want, then save only those to Pictures/Femilaa."))
        val status = toolStatusLine("Extracting images…")
        root.addView(status)
        data class ExtractedImage(val file: File, var selected: Boolean = true)
        val extracted = mutableListOf<ExtractedImage>()
        // v0.1.353 (big-PDF): lazy bounded thumbnails — the
        // old code decoded EVERY extracted image before the
        // grid appeared (390 bitmaps held at once).
        val extractThumbCache = LinkedHashMap<Int, Bitmap>(16, 0.75f, true)
        val extractVisible: MutableSet<Int> =
            Collections.synchronizedSet(mutableSetOf<Int>())
        val extractLoading = mutableSetOf<Int>()
        var extractAdapterRef: RecyclerView.Adapter<*>? = null
        val extractThumbQueue = ThumbQueue<Int>(
            isWanted = { it in extractVisible },
            render = { pos ->
                extracted.getOrNull(pos)?.let { decodeSampledThumb(it.file) }
            },
            onDrop = { pos -> safeUi { extractLoading.remove(pos) } },
            deliver = { pos, bmp ->
                safeUi {
                    extractLoading.remove(pos)
                    if (bmp != null && genericOverlay != null) {
                        if (extractThumbCache.containsKey(pos)) {
                            try { bmp.recycle() } catch (_: Throwable) { }
                        } else {
                            extractThumbCache[pos] = bmp
                            genericOverlayBitmaps.add(bmp)
                            while (extractThumbCache.size > 60) {
                                val eldest = extractThumbCache.keys
                                    .firstOrNull { it !in extractVisible }
                                    ?: break
                                val old = extractThumbCache.remove(eldest)
                                if (old != null) {
                                    genericOverlayBitmaps.remove(old)
                                    try { old.recycle() } catch (_: Throwable) { }
                                }
                            }
                        }
                        extractAdapterRef?.notifyItemChanged(pos)
                    } else if (bmp != null) {
                        try { bmp.recycle() } catch (_: Throwable) { }
                    }
                }
            }
        )
        // Save button, declared up front so its label can follow
        // the selection count ("Save 13 images" → "Save 5 images").
        var btnSave: TextView? = null
        fun updateSaveButton() {
            val n = extracted.count { it.selected }
            btnSave?.text = if (extracted.isEmpty()) "Save images" else "Save $n image${if (n == 1) "" else "s"}"
        }
        // Grid adapter (same tap-to-toggle + check-badge pattern as
        // the Organize / Delete Pages thumbnail grids).
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = extracted.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val cell = FrameLayout(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT, dp(120)
                    ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
                }
                val iv = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val badge = TextView(parent.context).apply {
                    text = "✓"
                    textSize = 16f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(parent.context.getColor(R.color.femilaa_blue))
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(28), dp(28)).apply {
                        gravity = Gravity.END or Gravity.TOP
                        setMargins(0, dp(6), dp(6), 0)
                    }
                }
                cell.addView(iv)
                cell.addView(badge)
                return object : RecyclerView.ViewHolder(cell) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = extracted[position]
                holder.itemView.tag = position
                extractVisible.add(position)
                val cell = holder.itemView as FrameLayout
                val iv = cell.getChildAt(0) as ImageView
                val badge = cell.getChildAt(1) as TextView
                val thumb = extractThumbCache[position]
                iv.setImageBitmap(thumb)
                if (thumb == null && extractLoading.add(position)) {
                    extractThumbQueue.enqueue(position)
                }
                iv.alpha = if (item.selected) 1f else 0.45f
                badge.visibility = if (item.selected) View.VISIBLE else View.GONE
                cell.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    if (item.selected) setStroke(dp(2), cell.context.getColor(R.color.femilaa_blue))
                    else setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                cell.setOnClickListener {
                    item.selected = !item.selected
                    notifyItemChanged(position)
                    updateSaveButton()
                }
            }
            override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
                (holder.itemView.tag as? Int)?.let { extractVisible.remove(it) }
                super.onViewRecycled(holder)
            }
        }
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PdfToolsActivity, 3)
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        extractAdapterRef = adapter
        grid.adapter = adapter
        root.addView(grid)
        // Bottom row: Back (with the leave dialog) + Save selected.
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val btnBack = popupPillButton("Back", false) { attemptLeavePdf { dismissGenericOverlay() } }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(8) }
        }
        // (P-M15): double-tap guard for this save too.
        var savingImages = false
        btnSave = popupPillButton("Save images", true) {
            if (savingImages) return@popupPillButton
            val chosen = extracted.filter { it.selected }
            if (chosen.isEmpty()) {
                toast("Tick at least one image to save")
                return@popupPillButton
            }
            savingImages = true
            status.text = "Saving ${chosen.size} image(s)…"
            Thread {
                try {
                    var firstFile: File? = null
                    var firstUri: Uri? = null
                    var published = 0
                    for (item in chosen) {
                        val uri = MediaStoreSaver.save(this, item.file, MediaStoreSaver.Kind.IMAGE, item.file.name, ImageCompressor.formatOf(item.file).mime)
                        if (uri != null) {
                            // v0.1.260 (audit M-P3): record the save
                            // so dismiss does NOT move this file to
                            // Cache as "unsaved".
                            publishedUris[item.file] = uri
                            if (firstUri == null) {
                                firstUri = uri
                                firstFile = item.file
                            }
                            published++
                        }
                    }
                    safeUi {
                        if (published > 0 && firstUri != null && firstFile != null) {
                            // (P-H10): a partial save says how many
                            // failed instead of reporting clean success.
                            val failed = chosen.size - published
                            dismissGenericOverlay()
                            SavedDialog.show(this@PdfToolsActivity, firstFile, firstUri, ImageCompressor.formatOf(firstFile), thumbFile = firstFile, accentRes = R.color.femilaa_blue)
                            if (failed > 0) toast("Saved $published of ${chosen.size} image(s) — $failed failed")
                        } else {
                            savingImages = false
                            status.text = "Save failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { savingImages = false; status.text = "Save failed — check the file and try again" }
                }
            }.start()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(8) }
        }
        bottomRow.addView(btnBack)
        bottomRow.addView(btnSave)
        root.addView(bottomRow)
        // Extract on open, then fill the grid (all selected).
        // (P-H3): an abandoned extract must not fill the grid
        // after the user left.
        val job = startPdfJob()
        Thread {
            try {
                val outDir = File(hakunaaCacheDir(), "images_${System.currentTimeMillis()}").apply { mkdirs() }
                // (P-M12): null = the PDF could not be read at all
                // (corrupt/locked) — not "no images found".
                val created = PdfTools.extractImages(
                    input, outDir, isCancelled = { !jobAlive(job) }
                )
                    ?: run {
                        safeUi { if (jobAlive(job)) status.text = "Couldn't read this PDF" }
                        return@Thread
                    }
                // v0.1.353: no decode-all here — thumbnails
                // load lazily for visible cells only.
                val items = created.map { ExtractedImage(it) }
                safeUi {
                    if (!jobAlive(job)) return@safeUi
                    if (genericOverlay !== root) {
                        for (file in created) {
                            if (!publishedUris.containsKey(file)) {
                                moveUnsavedToCache(file)
                            }
                        }
                        return@safeUi
                    }
                    genericImageResultFiles = created
                    extracted.addAll(items)
                    adapter.notifyDataSetChanged()
                    updateSaveButton()
                    status.text = when {
                        extracted.isEmpty() -> "No images found in this PDF"
                        else -> "${extracted.size} image(s) found — tick the ones to save"
                    }
                }
            } catch (_: Throwable) {
                safeUi { status.text = "Extract failed — check the file and try again" }
            }
        }.start()
    }


    private fun pdfToJpg() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showPdfToJpgScreen(input, info.first)
                }
            }.start()
        }
    }

    // PDF to JPG — in-screen (v0.1.153, priority #1): the old flow
    // did everything with just a toast, no screen at all.
    private fun showPdfToJpgScreen(input: File, total: Int) {
        var dpi = 150f
        // (H-6): Back from the JPG results screen re-opens this
        // screen — newToolOverlay() clears genericImageResultFiles
        // WITHOUT moving the files to Cache first, so the converted
        // JPGs were stranded (Done then dismissed with an empty
        // list). Move them FIRST, exactly like Merge/Split Back —
        // moveUnsavedToCache renames them femilaa_* into Cache,
        // so they land exactly once and stay visible there.
        for (f in genericImageResultFiles) {
            if (!publishedUris.containsKey(f)) {
                moveUnsavedToCache(f)
            }
        }
        val root = newToolOverlay("PDF to JPG")
        trackToolInput(input)
        currentToolKey = "jpg"
        currentToolInput = input
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        val preview = toolPreviewBox()
        root.addView(preview)
        loadToolPreview(preview, input)
        root.addView(toolExplain("Turn every page into a JPG image. Each page is saved as its own photo in Pictures/Femilaa."))
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)
        body.addView(toolSectionLabel("Image quality"))
        body.addView(optionChipRow(listOf("150 DPI", "300 DPI"), 0) {
            dpi = if (it == 0) 150f else 300f
        })
        val status = toolStatusLine("")
        body.addView(status)
        // (P-M3): run guard — see Rotate above.
        var jpgConvertRunning = false
        root.addView(toolBottomRow("Convert") {
            if (jpgConvertRunning) return@toolBottomRow
            jpgConvertRunning = true
            status.text = "Converting $total page(s) to JPG…"
            val job = startPdfJob()
            Thread {
                try {
                    val outDir = File(hakunaaCacheDir(), "jpg_${System.currentTimeMillis()}").apply { mkdirs() }
                    // v0.1.353: real page progress in the
                    // status line + stops when the user leaves
                    // (390 pages no longer run silent/blind).
                    val created = PdfTools.pdfToJpg(
                        input, outDir, dpi,
                        onProgress = { page, totalPages ->
                            if (page % 5 == 0 || page == totalPages) {
                                safeUi {
                                    if (jobAlive(job)) {
                                        status.text =
                                            "Converting page $page of $totalPages…"
                                    }
                                }
                            }
                        },
                        isCancelled = { !jobAlive(job) }
                    )
                    safeUi {
                        jpgConvertRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (created.isEmpty()) {
                            status.text = "PDF to JPG failed — check the file and try again"
                        } else {
                            // v0.1.260 (audit M-P10): pdfToJpg
                            // returns the pages converted so far —
                            // warn when later pages failed instead
                            // of silently showing a partial set.
                            if (created.size < total) {
                                toast("Only ${created.size} of $total pages converted — some pages failed")
                            }
                            // v0.1.193: NO direct save — show every
                            // converted page in a grid; the user
                            // ticks the ones to save.
                            showPdfToJpgResults(input, total, created)
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { jpgConvertRunning = false; status.text = "PDF to JPG failed — check the file and try again" }
                }
            }.start()
        })
    }

    // PDF to JPG results (v0.1.193): every converted page as a
    // preview box in a grid (Extract Images pattern) — tap to
    // select, multiple select, "Save Selected" saves only the
    // ticked ones, "Save all" saves every page. Nothing is saved
    // until a Save button is tapped.
    private fun showPdfToJpgResults(input: File, total: Int, files: List<File>) {
        val root = newToolOverlay("PDF to JPG")
        // v0.1.260 (audit M-P3): track the converted pages so
        // dismiss moves any UNSAVED one to Cache (Back / Done
        // used to strand them in pdf/jpg_<ts>/).
        genericImageResultFiles = files
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        root.addView(toolExplain("Tick the images you want, then save only those to Pictures/Femilaa."))
        val status = toolStatusLine("${files.size} image(s) — all selected")
        root.addView(status)
        data class JpgImage(val file: File, var selected: Boolean = true)
        // v0.1.353 (big-PDF): lazy bounded thumbnails (was:
        // decode all 390 pages before the grid appeared).
        val images = files.map { JpgImage(it) }.toMutableList()
        val jpgThumbCache = LinkedHashMap<Int, Bitmap>(16, 0.75f, true)
        val jpgVisible: MutableSet<Int> =
            Collections.synchronizedSet(mutableSetOf<Int>())
        val jpgLoading = mutableSetOf<Int>()
        var jpgAdapterRef: RecyclerView.Adapter<*>? = null
        val jpgThumbQueue = ThumbQueue<Int>(
            isWanted = { it in jpgVisible },
            render = { pos ->
                images.getOrNull(pos)?.let { decodeSampledThumb(it.file) }
            },
            onDrop = { pos -> safeUi { jpgLoading.remove(pos) } },
            deliver = { pos, bmp ->
                safeUi {
                    jpgLoading.remove(pos)
                    if (bmp != null && genericOverlay != null) {
                        if (jpgThumbCache.containsKey(pos)) {
                            try { bmp.recycle() } catch (_: Throwable) { }
                        } else {
                            jpgThumbCache[pos] = bmp
                            genericOverlayBitmaps.add(bmp)
                            while (jpgThumbCache.size > 60) {
                                val eldest = jpgThumbCache.keys
                                    .firstOrNull { it !in jpgVisible }
                                    ?: break
                                val old = jpgThumbCache.remove(eldest)
                                if (old != null) {
                                    genericOverlayBitmaps.remove(old)
                                    try { old.recycle() } catch (_: Throwable) { }
                                }
                            }
                        }
                        jpgAdapterRef?.notifyItemChanged(pos)
                    } else if (bmp != null) {
                        try { bmp.recycle() } catch (_: Throwable) { }
                    }
                }
            }
        )
        var btnSaveSelected: TextView? = null
        fun updateSaveButton() {
            val n = images.count { it.selected }
            btnSaveSelected?.text = if (images.isEmpty()) "Save Selected" else "Save $n image${if (n == 1) "" else "s"}"
        }
        // (P-M15): double-tap guard for this save too.
        var savingJpg = false
        fun saveJpgFiles(chosen: List<JpgImage>) {
            if (savingJpg) return
            if (chosen.isEmpty()) {
                toast("Tick at least one image to save")
                return
            }
            savingJpg = true
            status.text = "Saving ${chosen.size} image(s)…"
            Thread {
                try {
                    var firstFile: File? = null
                    var firstUri: Uri? = null
                    var published = 0
                    for (item in chosen) {
                        val uri = MediaStoreSaver.save(this, item.file, MediaStoreSaver.Kind.IMAGE, item.file.name, ImageCompressor.formatOf(item.file).mime)
                        if (uri != null) {
                            // v0.1.260 (audit M-P3): record the save
                            // so dismiss does NOT move this file to
                            // Cache as "unsaved".
                            publishedUris[item.file] = uri
                            if (firstUri == null) {
                                firstUri = uri
                                firstFile = item.file
                            }
                            published++
                        }
                    }
                    safeUi {
                        if (published > 0 && firstUri != null && firstFile != null) {
                            // (P-H10): a partial save says how many
                            // failed instead of reporting clean success.
                            val failed = chosen.size - published
                            dismissGenericOverlay()
                            SavedDialog.show(this@PdfToolsActivity, firstFile, firstUri, ImageCompressor.formatOf(firstFile), thumbFile = firstFile, accentRes = R.color.femilaa_blue)
                            if (failed > 0) toast("Saved $published of ${chosen.size} image(s) — $failed failed")
                        } else {
                            savingJpg = false
                            status.text = "Save failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { savingJpg = false; status.text = "Save failed — check the file and try again" }
                }
            }.start()
        }
        // Grid (same tap-to-toggle + check-badge pattern as the
        // Extract Images grid).
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = images.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val cell = FrameLayout(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT, dp(120)
                    ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
                }
                val iv = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val badge = TextView(parent.context).apply {
                    text = "✓"
                    textSize = 16f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(parent.context.getColor(R.color.femilaa_blue))
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(28), dp(28)).apply {
                        gravity = Gravity.END or Gravity.TOP
                        setMargins(0, dp(6), dp(6), 0)
                    }
                }
                cell.addView(iv)
                cell.addView(badge)
                return object : RecyclerView.ViewHolder(cell) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = images[position]
                holder.itemView.tag = position
                jpgVisible.add(position)
                val cell = holder.itemView as FrameLayout
                val iv = cell.getChildAt(0) as ImageView
                val badge = cell.getChildAt(1) as TextView
                val thumb = jpgThumbCache[position]
                iv.setImageBitmap(thumb)
                if (thumb == null && jpgLoading.add(position)) {
                    jpgThumbQueue.enqueue(position)
                }
                iv.alpha = if (item.selected) 1f else 0.45f
                badge.visibility = if (item.selected) View.VISIBLE else View.GONE
                cell.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    if (item.selected) setStroke(dp(2), cell.context.getColor(R.color.femilaa_blue))
                    else setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                cell.setOnClickListener {
                    item.selected = !item.selected
                    notifyItemChanged(position)
                    updateSaveButton()
                }
            }
            override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
                (holder.itemView.tag as? Int)?.let { jpgVisible.remove(it) }
                super.onViewRecycled(holder)
            }
        }
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PdfToolsActivity, 3)
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        jpgAdapterRef = adapter
        grid.adapter = adapter
        root.addView(grid)
        btnSaveSelected = popupPillButton("Save Selected", true) {
            saveJpgFiles(images.filter { it.selected })
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(12) }
        }
        root.addView(btnSaveSelected)
        val btnSaveAll = popupPillButton("Save all", false) {
            saveJpgFiles(images.toList())
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(8) }
        }
        root.addView(btnSaveAll)
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnBack = popupPillButton("Back", false) {
            showPdfToJpgScreen(input, total)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
        }
        val btnDone = popupPillButton("Done", true) { dismissGenericOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) }
        }
        bottomRow.addView(btnBack)
        bottomRow.addView(btnDone)
        root.addView(bottomRow)
        // v0.1.353: thumbnails decode lazily for visible
        // cells only (jpgThumbQueue above); the grid, counts
        // and Save buttons are ready immediately.
        updateSaveButton()
    }

    private fun protectUnlockPdf() {
        // C-1: allowLocked — a locked file IS this tool's input.
        pickPdfThen(allowLocked = true) { input ->
            Thread {
                // C-1 (2026-12-06): a locked PDF can never pass
                // pageInfo — PDDocument.load throws
                // InvalidPasswordException, which pageInfo swallows
                // as null — so the screen never opened and Unlock
                // was dead. Check locked FIRST: a locked file opens
                // the screen with an unknown page count; a corrupt
                // (not locked) file still fails with the toast.
                val locked = PdfTools.isLocked(input)
                val info = if (locked) null else PdfTools.pageInfo(input, 0)
                safeUi {
                    if (locked) showProtectUnlockScreen(input, 0, locked = true)
                    else if (info == null) toast("Could not open this PDF")
                    else showProtectUnlockScreen(input, info.first)
                }
            }.start()
        }
    }

    // Protect / Unlock — in-screen (v0.1.153, Fixes #17 + #18).
    // The old flow was TWO plain dialogs over the menu (a "Protect
    // or Unlock?" choice list, then a bare password field). Now the
    // tool screen shows the preview, two professional option cards
    // (Protect / Unlock, each with its icon + what it does), and
    // the password field lives inside the screen.
    private fun showProtectUnlockScreen(input: File, total: Int, locked: Boolean = false) {
        trackToolInput(input)
        currentToolKey = "protect"
        currentToolInput = input
        // C-1 (2026-12-06): a locked PDF opens with an unknown
        // page count (total = 0) — Unlock is the mode that makes
        // sense for it, and the header says so instead of
        // claiming "0 page(s)".
        var mode = if (locked) 1 else 0 // 0 protect, 1 unlock
        // Analyze first (Alien, 2026-12-16): the file was
        // already checked before this screen opened, so the
        // impossible option is never offered as tappable — an
        // unlocked PDF cannot be unlocked, a locked PDF cannot
        // be locked again. That card is grey/disabled below and
        // the bottom action guards the same rule, so no process
        // can start only to fail at the end.
        val disabledMode = if (locked) 0 else 1
        // btnAction is the bottom Save button, created after the
        // option cards — declare it up front.
        var btnAction: TextView? = null
        // Keyboard handling refs (2026-12-16): assigned as the
        // scroll area / password row are created below; the IME
        // insets listener drives them so the field + bottom row
        // are never hidden behind the keyboard.
        var scrollRef: ScrollView? = null
        var pwRowRef: LinearLayout? = null
        var etPasswordRef: EditText? = null
        // v0.1.356: confirm-password row (Lock mode only).
        var confirmRowRef: LinearLayout? = null
        var etConfirmRef: EditText? = null
        var ensurePwVisible: ((Boolean) -> Unit)? = null
        val root = newToolOverlay("Protect / Unlock")
        // v0.1.198 Fix 3a: block screenshots on this screen only
        // (password visible here). Cleared in dismissGenericOverlay.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        // Dynamic keyboard movement (Alien, 2026-12-16: typing
        // sometimes hid the password field — it must ALWAYS
        // stay visible, moving smoothly WITH the keyboard, no
        // sudden jump). The app is edge-to-edge with
        // targetSdk 36, so ADJUST_RESIZE alone no longer
        // shrinks the window: it stays full-height behind the
        // keyboard. Take the IME inset as bottom padding on
        // THIS overlay root instead — applied on every IME
        // animation frame (WindowInsetsAnimationCompat), so
        // the scroll area shrinks and the pinned Back +
        // Lock/Unlock row rides up exactly with the keyboard
        // top edge, always above it. This replaces the
        // navigation-bar-only listener newToolOverlay
        // installed, so the nav inset is kept too:
        // bottom = 16dp + max(nav, ime). On API < 30 the IME
        // inset reports 0 and ADJUST_RESIZE still resizes the
        // window itself — both paths land above the keyboard,
        // never double-padded. dismissGenericOverlay restores
        // ADJUST_UNSPECIFIED. The design is the original
        // v0.1.326 screen; nothing visual changes.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        fun applyImeInsets(insets: WindowInsetsCompat) {
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(
                baseLeft, baseTop, baseRight,
                dp(16) + maxOf(nav.bottom, ime.bottom)
            )
            // Keep the password row inside the shrinking
            // viewport on the same frame the keyboard moves —
            // incremental scrollTo per frame IS the smooth
            // dynamic lift, never a jump.
            if (ime.bottom > 0) {
                root.post { ensurePwVisible?.invoke(false) }
            }
        }
        // Defer the final insets while the IME animation runs
        // and apply the per-frame values from onProgress, so
        // the padding follows the keyboard exactly. When the
        // animation ends, apply the settled insets once.
        var imeAnimDeferred = false
        var lastInsets: WindowInsetsCompat? = null
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            lastInsets = insets
            if (!imeAnimDeferred) applyImeInsets(insets)
            insets
        }
        ViewCompat.setWindowInsetsAnimationCallback(
            root,
            object : WindowInsetsAnimationCompat.Callback(
                DISPATCH_MODE_STOP
            ) {
                override fun onPrepare(
                    animation: WindowInsetsAnimationCompat
                ) {
                    if (animation.typeMask and
                        WindowInsetsCompat.Type.ime() != 0
                    ) {
                        imeAnimDeferred = true
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    if (imeAnimDeferred) applyImeInsets(insets)
                    return insets
                }

                override fun onEnd(
                    animation: WindowInsetsAnimationCompat
                ) {
                    if (imeAnimDeferred) {
                        imeAnimDeferred = false
                        lastInsets?.let { applyImeInsets(it) }
                    }
                }
            }
        )
        // API < 30 fallback: no IME insets, ADJUST_RESIZE
        // shrinks the window instead. Whenever the root gets
        // shorter while the password field is focused, lift
        // the row into view. On API 30+ the root height never
        // changes (padding does) and the insets path above
        // already handled it, so this is a no-op there.
        root.addOnLayoutChangeListener { _, _, top, _, bottom,
            _, oldTop, _, oldBottom ->
            if (android.os.Build.VERSION.SDK_INT < 30 &&
                bottom - top < oldBottom - oldTop
            ) {
                root.post { ensurePwVisible?.invoke(false) }
            }
        }
        ViewCompat.requestApplyInsets(root)
        // Fixed bottom buttons (Alien, 2026-12-16): ONLY the
        // header and the Back + Lock/Unlock row live outside
        // the scroll area. Everything else — file line,
        // preview, explain, cards, info, password, status —
        // is inside the weight-1 ScrollView, so the content
        // scrolls and the 2 buttons stay fixed at the bottom
        // on every screen height. With the keyboard open the
        // IME bottom padding above lifts that fixed row to sit
        // directly above the keyboard, always visible; the
        // scroll area simply gets shorter. (Before, preview +
        // explain were fixed outside the scroll, so on shorter
        // screens with the keyboard up the fixed heights could
        // overflow and push the buttons down/hidden.)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)
        scrollRef = scroll
        body.addView(toolFileLine(if (locked) "${input.name} • Locked PDF" else "${input.name} • $total page(s)"))
        val preview = toolPreviewBox()
        body.addView(preview)
        loadToolPreview(preview, input)
        body.addView(toolExplain("Lock your PDF with a password, or remove the password from one you already locked."))

        // v0.1.193: Instructions + specifications box, BELOW the
        // Lock/Unlock cards — it updates with the selected mode.
        // Created up front (before optionCard) so the card click
        // listener can refresh it.
        val infoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                setStroke(dp(1), getColor(R.color.femilaa_blue))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val infoTitle = TextView(this).apply {
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val infoLines = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(0, dp(4), 0, 0)
        }
        infoBox.addView(infoTitle)
        infoBox.addView(infoLines)
        fun refreshInfoBox() {
            // v0.1.198 Fix 3b: bottom button label follows the
            // mode. Null-safe — runs during setup before btnAction
            // is assigned, and on every card tap after.
            btnAction?.text = if (mode == 0) "Lock PDF" else "Unlock PDF"
            if (mode == 0) {
                infoTitle.text = "Lock — Instructions"
                infoLines.text = "• Sets a password on this PDF.\n" +
                    "• Anyone opening it must type the password.\n" +
                    "• Use at least 4 characters.\n" +
                    "• Type it twice to confirm.\n" +
                    "• Keep the password safe — it cannot be recovered."
            } else {
                infoTitle.text = "Unlock — Instructions"
                infoLines.text = "• Removes the password from this PDF.\n" +
                    "• You must know the current password.\n" +
                    "• Opens freely, no password.\n" +
                    "• If the password is wrong, nothing is changed."
            }
        }

        val cards = mutableListOf<LinearLayout>()
        fun paintCards() {
            for (i in cards.indices) {
                val sel = i == mode
                val disabled = i == disabledMode
                // Grey out the impossible option (icon + text
                // included) and make it non-tappable; the valid
                // option keeps the original selected styling.
                cards[i].alpha = if (disabled) 0.45f else 1f
                cards[i].isClickable = !disabled
                cards[i].isFocusable = !disabled
                cards[i].background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    if (sel && !disabled) {
                        setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                        setStroke(dp(2), getColor(R.color.femilaa_blue))
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                }
            }
        }
        fun optionCard(
            title: String, desc: String, kind: PdfIconView.Kind, index: Int
        ): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                isClickable = true
                isFocusable = true
            }
            val icon = PdfIconView(this).apply {
                this.kind = kind
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            }
            card.addView(icon)
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(12) }
            }
            col.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            })
            col.addView(TextView(this).apply {
                text = desc
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                setPadding(0, dp(2), 0, 0)
            })
            card.addView(col)
            card.setOnClickListener {
                // Impossible option for this file: never select.
                if (index == disabledMode) return@setOnClickListener
                mode = index
                paintCards()
                refreshInfoBox()
                confirmRowRef?.visibility =
                    if (mode == 0) View.VISIBLE else View.GONE
            }
            cards.add(card)
            return card
        }
        body.addView(optionCard(
            "Protect PDF",
            if (locked) "This PDF is already locked."
            else "Lock this PDF with a password. Anyone opening it must type the password.",
            PdfIconView.Kind.LOCK, 0
        ))
        body.addView(optionCard(
            "Unlock PDF",
            if (locked) "Remove the password from a locked PDF. You must know the current password."
            else "This PDF has no password to remove.",
            PdfIconView.Kind.UNLOCK, 1
        ))
        paintCards()
        refreshInfoBox()
        body.addView(infoBox)

        // v0.1.193: professional password field with a Show /
        // Hide toggle (the password is never shown in a popup).
        var pwVisible = false
        val etPassword = EditText(this).apply {
            hint = "Type a password"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = inputBoxBackground()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val tvShowPw = TextView(this).apply {
            text = "Show"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_blue))
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(4), dp(12))
            isClickable = true
            isFocusable = true
        }
        tvShowPw.setOnClickListener {
            pwVisible = !pwVisible
            val selStart = etPassword.selectionStart
            val selEnd = etPassword.selectionEnd
            etPassword.inputType = if (pwVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etConfirmRef?.inputType = etPassword.inputType
            tvShowPw.text = if (pwVisible) "Hide" else "Show"
            try {
                etPassword.setSelection(selStart.coerceAtLeast(0), selEnd.coerceAtLeast(0))
            } catch (_: Throwable) { }
        }
        val pwRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        pwRow.addView(etPassword)
        pwRow.addView(tvShowPw)
        body.addView(pwRow)
        pwRowRef = pwRow
        etPasswordRef = etPassword
        // v0.1.356: confirm field, same style as the password
        // row above, Lock mode only (Unlock needs no confirm).
        // A typo here used to lock the PDF with a password
        // nobody knew. Show/Hide above controls both fields.
        val etConfirm = EditText(this).apply {
            hint = "Type the password again"
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = inputBoxBackground()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (mode == 0) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        confirmRow.addView(etConfirm)
        // Spacer matching the Show toggle width so both
        // fields align exactly.
        confirmRow.addView(TextView(this).apply {
            text = "Show"
            textSize = 13f
            visibility = View.INVISIBLE
            setPadding(dp(12), dp(12), dp(4), dp(12))
        })
        body.addView(confirmRow)
        confirmRowRef = confirmRow
        etConfirmRef = etConfirm
        etConfirm.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                etConfirm.post { ensurePwVisible?.invoke(true) }
            }
        }
        // Lift the password row fully inside the visible
        // scroll area. Called on every IME animation frame
        // (smooth=false: small incremental steps that track
        // the keyboard) and on focus (smooth=true). The status
        // line below the row guarantees enough scroll room, so
        // the row can always reach the visible area.
        ensurePwVisible = { smooth ->
            val sc = scrollRef
            val row = if (etConfirmRef?.isFocused == true) {
                confirmRowRef
            } else {
                pwRowRef
            }
            if (sc != null && row != null &&
                (etPasswordRef?.isFocused == true ||
                    etConfirmRef?.isFocused == true) && sc.height > 0
            ) {
                val viewTop = sc.scrollY
                val viewBottom = viewTop + sc.height
                val target = when {
                    row.bottom + dp(12) > viewBottom ->
                        row.bottom + dp(12) - sc.height
                    row.top < viewTop -> (row.top - dp(8)).coerceAtLeast(0)
                    else -> viewTop
                }
                if (target != viewTop) {
                    if (smooth) sc.smoothScrollTo(0, target)
                    else sc.scrollTo(0, target)
                }
            }
        }
        etPassword.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                // Keyboard already open: glide the row up.
                // Keyboard still rising: the per-frame IME
                // insets keep lifting it in step.
                etPassword.post { ensurePwVisible?.invoke(true) }
            }
        }
        val status = toolStatusLine("")
        body.addView(status)

        // Fixed bottom row: direct child of root AFTER the
        // weight-1 scroll area — never inside the scroll, never
        // shrunk (fixed 52dp buttons), always at the bottom;
        // IME padding lifts it above the keyboard.
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val btnBack = popupPillButton("Back", false) { attemptLeavePdf { dismissGenericOverlay() } }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        // v0.1.193: bottom row is Back + action. The action runs
        // the protect/unlock and shows the preview/result screen —
        // it never saves directly. Label is "Lock PDF" in Lock
        // mode, "Unlock PDF" in Unlock mode. It MUST be created
        // with the current mode's label: a locked PDF opens in
        // Unlock mode, and refreshInfoBox() above ran while
        // btnAction was still null — hardcoding the Lock label
        // here left Unlock screens showing the Lock name until a
        // card was tapped (Alien, 2026-12-16). refreshInfoBox()
        // keeps it in sync on every later mode switch.
        btnAction = popupPillButton(if (mode == 0) "Lock PDF" else "Unlock PDF", true) {
            // Defense in depth: the impossible mode is disabled
            // above, but never start a process that can only fail.
            if (mode == disabledMode) {
                status.text = if (locked) "This PDF is already locked"
                else "This PDF has no password to remove"
                return@popupPillButton
            }
            val password = etPassword.text.toString()
            if (password.isEmpty()) {
                status.text = "Type a password first"
                return@popupPillButton
            }
            if (mode == 0 && password.length < 4) {
                status.text = "Use at least 4 characters for the password"
                return@popupPillButton
            }
            if (mode == 0) {
                val confirm = etConfirmRef?.text?.toString() ?: ""
                if (confirm.isEmpty()) {
                    status.text = "Type the password again to confirm"
                    return@popupPillButton
                }
                if (confirm != password) {
                    status.text = "Passwords do not match — type again"
                    return@popupPillButton
                }
            }
            status.text = if (mode == 0) "Protecting PDF…" else "Unlocking PDF…"
            if (mode == 0) runProtect(input, password, total) else runUnlock(input, password, total)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        // Sync once now that btnAction exists, so the label can
        // never drift from the selected mode on first show.
        refreshInfoBox()
        bottomRow.addView(btnBack)
        bottomRow.addView(btnAction)
        root.addView(bottomRow)
    }


    private fun runProtect(input: File, password: String, total: Int) {
        toast("Protecting PDF…")
        val job = startPdfJob()
        Thread {
            try {
                // v0.1.260 (audit L-P10): an already-locked PDF
                // used to fail with a generic "Protect failed" —
                // say so accurately instead.
                if (PdfTools.isLocked(input)) {
                    safeUi { if (jobAlive(job)) toast("This PDF is already locked") }
                    return@Thread
                }
                val out = File(hakunaaCacheDir(), "femilaa_protected_${System.currentTimeMillis()}.pdf")
                val ok = PdfTools.protect(input, out, password)
                safeUi {
                    if (!jobAlive(job) || genericOverlay == null) return@safeUi
                    // v0.1.193: NO direct save — preview/result
                    // screen first; only its Save button publishes.
                    if (ok) showPdfResultScreen("Protect / Unlock", out, total, "Protected — a password is set")
                    else toast("Protect failed — check the file and try again")
                }
            } catch (_: Throwable) {
                safeUi { if (jobAlive(job)) toast("Protect failed — check the file and try again") }
            }
        }.start()
    }

    private fun runUnlock(input: File, password: String, total: Int) {
        toast("Unlocking PDF…")
        val job = startPdfJob()
        Thread {
            try {
                // v0.1.260 (audit L-P10): unlocking a never-locked
                // PDF used to report success — say so accurately.
                if (!PdfTools.isLocked(input)) {
                    safeUi { if (jobAlive(job)) toast("This PDF is not locked") }
                    return@Thread
                }
                val out = File(hakunaaCacheDir(), "femilaa_unlocked_${System.currentTimeMillis()}.pdf")
                val ok = PdfTools.unlock(input, out, password)
                // C-1 (2026-12-06): a locked input opened with an
                // unknown page count (total = 0) — read the real
                // count from the unlocked output so the result
                // screen does not claim "0 page(s)".
                val shownTotal = if (ok && total <= 0) PdfTools.pageInfo(out, 0)?.first ?: 0 else total
                safeUi {
                    if (!jobAlive(job) || genericOverlay == null) return@safeUi
                    // v0.1.193: NO direct save — preview/result
                    // screen first; only its Save button publishes.
                    if (ok) showPdfResultScreen("Protect / Unlock", out, shownTotal, "Unlocked — password removed")
                    else toast("Unlock failed — wrong password or file not locked")
                }
            } catch (_: Throwable) {
                safeUi { if (jobAlive(job)) toast("Unlock failed — wrong password or file not locked") }
            }
        }.start()
    }

    private fun organizePdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showOrganizeScreen(input, info.first)
                }
            }.start()
        }
    }

    // Organize PDF — full rebuild (v0.1.153, Fix #22). The old flow
    // was a plain type-the-order dialog asking the user to TYPE
    // numbers (e.g. 3,1,2) — that dialog is GONE. Like the
    // professional organizer in the user's reference screenshot:
    // an in-screen grid of REAL page thumbnails, tap to select,
    // drag to reorder, delete / duplicate / rotate in the top bar,
    // Done tick to save, + add-pages card.
    private fun showOrganizeScreen(input: File, total: Int) {
        val items = (0 until total).map { PdfTools.PageRef(input, it, 0) }.toMutableList()
        val root = newToolOverlay("Organize PDF")
        trackToolInput(input)
        currentToolKey = "organize"
        currentToolInput = input
        val fileLine = toolFileLine("${input.name} • $total page(s)")
        root.addView(fileLine)
        // (P-H5): the rebuilt PDF is made of Form XObjects — warn
        // BEFORE the user runs it, instead of silently dropping
        // annotations, links and form fields.
        root.addView(toolExplain("Note: annotations, links, outlines and form fields are not kept in the rebuilt PDF."))
        fun refreshFileLine() {
            fileLine.text = "${input.name} • ${items.size} page(s)"
        }
        val status = toolStatusLine("Drag pages to reorder • Tap a page to select it")
        // Action row: Delete / Duplicate / Rotate 90°.
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        lateinit var adapter: PageGridAdapter
        fun refreshActions() {
            // Actions only make sense with a selection — dim them
            // (by lowering alpha) when nothing is selected.
            val hasSel = adapter.selected.isNotEmpty()
            for (i in 0 until actionRow.childCount) {
                actionRow.getChildAt(i).alpha = if (hasSel) 1f else 0.4f
            }
        }
        fun actionPill(text: String, onClick: () -> Unit): TextView {
            return popupPillButton(text, false) {
                if (adapter.selected.isEmpty()) {
                    status.text = "Tap pages to select them first"
                    return@popupPillButton
                }
                onClick()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    if (actionRow.childCount > 0) marginStart = dp(8)
                }
            }
        }
        actionRow.addView(actionPill("Delete") {
            val sel = adapter.selected.sortedDescending()
            for (pos in sel) {
                adapter.evictThumb(items[pos])
                items.removeAt(pos)
            }
            adapter.selected.clear()
            adapter.notifyDataSetChanged()
            refreshFileLine()
            refreshActions()
            status.text = "Deleted — ${items.size} page(s) left"
        })
        actionRow.addView(actionPill("Duplicate") {
            val sel = adapter.selected.sorted()
            var offset = 0
            for (pos in sel) {
                val at = pos + 1 + offset
                items.add(at, items[pos + offset])
                offset++
            }
            adapter.selected.clear()
            adapter.notifyDataSetChanged()
            refreshFileLine()
            refreshActions()
            status.text = "Duplicated — ${items.size} page(s)"
        })
        actionRow.addView(actionPill("Rotate 90°") {
            val sel = adapter.selected.sorted()
            for (pos in sel) {
                val old = items[pos]
                // (LOW): evict the old rotation's thumbnail, or
                // every Rotate tap adds a bitmap that lives until
                // the screen is dismissed.
                adapter.evictThumb(old)
                items[pos] = old.copy(rotation = (old.rotation + 90) % 360)
            }
            adapter.selected.clear()
            adapter.notifyDataSetChanged()
            refreshActions()
            status.text = "Rotated 90°"
        })
        root.addView(actionRow)

        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PdfToolsActivity, 3)
            clipToPadding = false
            setPadding(dp(4), dp(8), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        adapter = PageGridAdapter(items, true,
            onTap = { pos ->
                if (adapter.selected.contains(pos)) adapter.selected.remove(pos)
                else adapter.selected.add(pos)
                adapter.notifyItemChanged(pos)
                refreshActions()
            },
            onAdd = {
                pickPdfThen { file ->
                    Thread {
                        val info = PdfTools.pageInfo(file, 0)
                        safeUi {
                            if (info == null) {
                                toast("Could not open that PDF")
                            } else {
                                trackToolInput(file)
                                val start = items.size
                                for (i in 0 until info.first) {
                                    items.add(PdfTools.PageRef(file, i, 0))
                                }
                                adapter.notifyItemRangeInserted(start, info.first)
                                refreshFileLine()
                                status.text = "Added ${info.first} page(s) — ${items.size} total"
                            }
                        }
                    }.start()
                }
            }
        )
        grid.adapter = adapter
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                if (from >= items.size || to >= items.size) return false
                Collections.swap(items, from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                adapter.selected.clear()
                adapter.notifyDataSetChanged()
                refreshActions()
            }
        })
        touchHelper.attachToRecyclerView(grid)
        root.addView(grid)
        root.addView(status)
        refreshActions()
        // (P-M3): run guard — see Rotate above.
        var organizeRunning = false
        root.addView(toolBottomRow("Done") {
            if (organizeRunning) return@toolBottomRow
            if (items.isEmpty()) {
                status.text = "Add at least 1 page"
                return@toolBottomRow
            }
            organizeRunning = true
            status.text = "Building organized PDF…"
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_organized_${System.currentTimeMillis()}.pdf")
                    val ok = PdfTools.rebuildPages(
                        items.toList(), out,
                        onProgress = { page, totalPages ->
                            safeUi {
                                if (jobAlive(job)) {
                                    status.text =
                                        "Building organized PDF… page $page of $totalPages"
                                }
                            }
                        }
                    )
                    val pageCount = items.size
                    safeUi {
                        organizeRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (ok) {
                            // v0.1.258: NO direct save — show the
                            // 3-result screen (Original / Compressed
                            // / Small); only its Save button
                            // publishes the selected variant.
                            showOrganizeResults(out, pageCount)
                        } else {
                            status.text = "Organize failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { organizeRunning = false; status.text = "Organize failed — check the file and try again" }
                }
            }.start()
        })
    }

    // ------------------------------------------------------------------
    // Organize PDF — 3-result screen (v0.1.258, user 2026-12-04
    // 08:19 IST + approved mockup v3 organize-result-redesign-v3.png).
    // After reordering, the organized PDF is offered in 3 sizes —
    // Original (as-is), Compressed (150 DPI / JPEG 82%), Small
    // (100 DPI / JPEG 70%) — in the Smart results professional
    // style: top preview, selectable rows with a View pill each,
    // Back + Save pinned at the bottom. Save publishes the
    // SELECTED variant; the other two go to Cache on exit (the
    // global unsaved -> Cache rule, via organizeResultFiles).
    // ------------------------------------------------------------------
    private fun showOrganizeResults(original: File, pageCount: Int) {
        val root = newToolOverlay("Organize PDF")
        // (H7): track the original NOW, not when the variants
        // finish — leaving while they compute still moves it to
        // Cache (fresh expiry) instead of stranding it in pdf/.
        synchronized(variantResultLock) {
            organizeResultFiles = listOf(original)
        }
        val originalSize = original.length()
        root.addView(toolFileLine("${original.name} • $pageCount page(s) • Reordered"))
        // Top preview — first page of the organized PDF (user:
        // "Top la Preview um irukanum la Perfect a").
        val preview = toolPreviewBox()
        root.addView(preview)
        loadToolPreview(preview, original)
        val resultsLabel = TextView(this).apply {
            text = "Results"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(resultsLabel)
        // Progress while the 2 compressed variants compute.
        val progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(24) }
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 2
            progress = 0
            progressTintList = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
            progressBackgroundTintList = ColorStateList.valueOf(AppTheme.progressTrack(Color.parseColor("#E3EAF2")))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            )
        }
        val tvProgress = TextView(this).apply {
            text = "Preparing Compressed and Small…"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        progressBox.addView(progressBar)
        progressBox.addView(tvProgress)
        root.addView(progressBox)
        // Results box — the 3 rows share it by weight, so all 3
        // always fit on one screen and the buttons stay pinned.
        val resultsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(resultsBox)
        val hintLine = toolExplain("Tap a result to select it, then Save.")
        root.addView(hintLine)
        val status = toolStatusLine("")
        root.addView(status)
        // Selection state — Original selected by default.
        var selectedIdx = 0
        var selectedFile: File = original
        val rowViews = mutableListOf<LinearLayout>()
        val rowChecks = mutableListOf<TextView>()
        fun refreshSelection() {
            for (i in rowViews.indices) {
                val sel = i == selectedIdx
                rowViews[i].background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * resources.displayMetrics.density
                    setColor(AppTheme.bg(Color.WHITE))
                    if (sel) setStroke(dp(2), getColor(R.color.femilaa_blue))
                    else setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                rowChecks[i].visibility = if (sel) View.VISIBLE else View.INVISIBLE
            }
        }
        // One result row (Smart professional style): white card,
        // label + size, View pill, selection check.
        fun buildOrganizeRow(label: String, sizeText: String, file: File, index: Int): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * resources.displayMetrics.density
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                ).apply { topMargin = dp(4); bottomMargin = dp(4) }
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                val outValue = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                foreground = getDrawable(outValue.resourceId)
            }
            row.setOnClickListener {
                selectedIdx = index
                selectedFile = file
                refreshSelection()
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvLabel = TextView(this).apply {
                text = label
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            }
            val tvSize = TextView(this).apply {
                text = sizeText
                textSize = 12f
                setTextColor(getColor(R.color.femilaa_text_secondary))
            }
            left.addView(tvLabel)
            left.addView(tvSize)
            row.addView(left)
            row.addView(viewPillButton { viewPdf(file) })
            val check = TextView(this).apply {
                text = "✓"
                textSize = 20f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_blue))
                visibility = View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            }
            row.addView(check)
            rowViews.add(row)
            rowChecks.add(check)
            return row
        }
        fun savedPercentText(file: File): String {
            val orig = original.length()
            val size = file.length()
            if (orig <= 0 || size >= orig) return ""
            val pct = ((orig - size) * 100 / orig).toInt()
            return "  •  $pct% smaller"
        }
        // Bottom Back + Save (equal width, toolBottomRow style).
        // Save publishes the SELECTED variant only.
        var saving = false
        root.addView(toolBottomRow("Save") {
            if (saving) return@toolBottomRow
            saving = true
            status.text = "Saving…"
            val toSave = selectedFile
            Thread {
                try {
                    val savedUri = publishPdfUri(toSave)
                    safeUi {
                        if (savedUri != null && genericOverlay == null) {
                            saving = false
                            toast("Saved to Documents/Femilaa")
                        } else if (savedUri != null) {
                            dismissGenericOverlay()
                            showSavedPdfDialog(toSave, savedUri)
                        } else {
                            saving = false
                            status.text = "Save failed — try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi {
                        saving = false
                        status.text = "Save failed — try again"
                    }
                }
            }.start()
        })
        // Build Compressed (150/82) + Small (100/70) in the
        // background, then show the rows. (P-H6): a variant row
        // appears ONLY when the variant is actually smaller —
        // compressSmart can make a file BIGGER, and the old
        // fallback showed the Original under the "Compressed" /
        // "Small" label.
        val job = startPdfJob()
        Thread {
            val ts = System.currentTimeMillis()
            val compFile = File(hakunaaCacheDir(), "femilaa_organized_comp_$ts.pdf")
            val smallFile = File(hakunaaCacheDir(), "femilaa_organized_small_$ts.pdf")
            // (H7): isCancelled stops the encode promptly when
            // the user leaves/saves before the variants are ready
            // (compressSmart deletes its partial output), and the
            // size comparison uses the captured originalSize —
            // after leaving, the original has been moved to Cache
            // and original.length() would read 0. Each finished
            // variant registers at once; if the job was already
            // cancelled it moves itself to Cache, and no further
            // variant is started.
            val compOk = try {
                PdfTools.compressSmart(
                    original, compFile, 150, 0.82f,
                    isCancelled = { !jobAlive(job) }
                ) >= 0 &&
                    compFile.exists() && compFile.length() > 0 &&
                    compFile.length() < originalSize
            } catch (_: Throwable) { false }
            if (compOk) {
                if (!registerVariantResult(job, compFile, true)) {
                    moveUnsavedToCacheOrWarn(compFile)
                }
            } else {
                try { compFile.delete() } catch (_: Throwable) { }
            }
            if (!jobAlive(job)) return@Thread
            safeUi { if (jobAlive(job)) progressBar.progress = 1 }
            val smallOk = try {
                PdfTools.compressSmart(
                    original, smallFile, 100, 0.70f,
                    isCancelled = { !jobAlive(job) }
                ) >= 0 &&
                    smallFile.exists() && smallFile.length() > 0 &&
                    smallFile.length() < originalSize
            } catch (_: Throwable) { false }
            if (smallOk) {
                if (!registerVariantResult(job, smallFile, true)) {
                    moveUnsavedToCacheOrWarn(smallFile)
                }
            } else {
                try { smallFile.delete() } catch (_: Throwable) { }
            }
            safeUi {
                if (!jobAlive(job) || genericOverlay == null) return@safeUi
                progressBar.progress = 2
                progressBox.visibility = View.GONE
                // Only real variants get rows — Original is always
                // row 0; the rest follow in order. (H7): the files
                // are already tracked (original at open, variants
                // on completion) — no assignment here to race a
                // leave that happened while rows were building.
                val pages = "$pageCount page(s)"
                var rowIdx = 0
                resultsBox.addView(buildOrganizeRow(
                    "Original",
                    "${FileUtils.formatSize(original.length())}  •  $pages",
                    original, rowIdx++
                ))
                if (compOk) {
                    resultsBox.addView(buildOrganizeRow(
                        "Compressed",
                        "${FileUtils.formatSize(compFile.length())}  •  $pages${savedPercentText(compFile)}",
                        compFile, rowIdx++
                    ))
                }
                if (smallOk) {
                    resultsBox.addView(buildOrganizeRow(
                        "Small",
                        "${FileUtils.formatSize(smallFile.length())}  •  $pages${savedPercentText(smallFile)}",
                        smallFile, rowIdx++
                    ))
                }
                refreshSelection()
            }
        }.start()
    }


private fun deletePagesPdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showDeletePagesScreen(input, info.first)
                }
            }.start()
        }
    }

    // Page Numbers 3-result screen — NEW in v0.1.258 (user
    // 2026-12-04 09:06 IST: "And page Number oda result page um
    // redesign pananum.... Preview elam Kati.. Nama already
    // professional mari.. Save panra style.. Same 3 Results
    // ingayum." + approved mockup page-numbers-result-redesign-
    // v1.png). Same professional design as the Organize 3-result
    // screen: top preview, 3 results (Original / Compressed /
    // Small, each with View), row tap selects, Save publishes
    // the selected variant only. Unsaved variants go to Cache
    // (global unsaved -> Cache rule, via pageNumbersResultFiles).
    // ------------------------------------------------------------------
    private fun showPageNumbersResults(numbered: File, pageCount: Int) {
        val root = newToolOverlay("Page Numbers")
        // (H7): track the numbered file NOW — same rule as
        // Organize above.
        synchronized(variantResultLock) {
            pageNumbersResultFiles = listOf(numbered)
        }
        val numberedSize = numbered.length()
        root.addView(toolFileLine("${numbered.name} • $pageCount page(s) • Numbers added"))
        // Top preview — first page of the numbered PDF.
        val preview = toolPreviewBox()
        root.addView(preview)
        loadToolPreview(preview, numbered)
        val resultsLabel = TextView(this).apply {
            text = "Results"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(resultsLabel)
        // Progress while the 2 compressed variants compute.
        val progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(24) }
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 2
            progress = 0
            progressTintList = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
            progressBackgroundTintList = ColorStateList.valueOf(AppTheme.progressTrack(Color.parseColor("#E3EAF2")))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            )
        }
        val tvProgress = TextView(this).apply {
            text = "Preparing Compressed and Small…"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        progressBox.addView(progressBar)
        progressBox.addView(tvProgress)
        root.addView(progressBox)
        // Results box — the 3 rows share it by weight, so all 3
        // always fit on one screen and the buttons stay pinned.
        val resultsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(resultsBox)
        val hintLine = toolExplain("Tap a result to select it, then Save.")
        root.addView(hintLine)
        val status = toolStatusLine("")
        root.addView(status)
        // Selection state — Original selected by default.
        var selectedIdx = 0
        var selectedFile: File = numbered
        val rowViews = mutableListOf<LinearLayout>()
        val rowChecks = mutableListOf<TextView>()
        fun refreshSelection() {
            for (i in rowViews.indices) {
                val sel = i == selectedIdx
                rowViews[i].background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * resources.displayMetrics.density
                    setColor(AppTheme.bg(Color.WHITE))
                    if (sel) setStroke(dp(2), getColor(R.color.femilaa_blue))
                    else setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                rowChecks[i].visibility = if (sel) View.VISIBLE else View.INVISIBLE
            }
        }
        // One result row (Smart professional style): white card,
        // label + size, View pill, selection check.
        fun buildPageNumbersRow(label: String, sizeText: String, file: File, index: Int): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * resources.displayMetrics.density
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                ).apply { topMargin = dp(4); bottomMargin = dp(4) }
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                val outValue = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                foreground = getDrawable(outValue.resourceId)
            }
            row.setOnClickListener {
                selectedIdx = index
                selectedFile = file
                refreshSelection()
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvLabel = TextView(this).apply {
                text = label
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
            }
            val tvSize = TextView(this).apply {
                text = sizeText
                textSize = 12f
                setTextColor(getColor(R.color.femilaa_text_secondary))
            }
            left.addView(tvLabel)
            left.addView(tvSize)
            row.addView(left)
            row.addView(viewPillButton { viewPdf(file) })
            val check = TextView(this).apply {
                text = "✓"
                textSize = 20f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_blue))
                visibility = View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            }
            row.addView(check)
            rowViews.add(row)
            rowChecks.add(check)
            return row
        }
        fun savedPercentText(file: File): String {
            val orig = numbered.length()
            val size = file.length()
            if (orig <= 0 || size >= orig) return ""
            val pct = ((orig - size) * 100 / orig).toInt()
            return "  •  $pct% smaller"
        }
        // Bottom Back + Save (equal width, toolBottomRow style).
        // Save publishes the SELECTED variant only.
        var saving = false
        root.addView(toolBottomRow("Save") {
            if (saving) return@toolBottomRow
            saving = true
            status.text = "Saving…"
            val toSave = selectedFile
            Thread {
                try {
                    val savedUri = publishPdfUri(toSave)
                    safeUi {
                        if (savedUri != null && genericOverlay == null) {
                            saving = false
                            toast("Saved to Documents/Femilaa")
                        } else if (savedUri != null) {
                            dismissGenericOverlay()
                            showSavedPdfDialog(toSave, savedUri)
                        } else {
                            saving = false
                            status.text = "Save failed — try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi {
                        saving = false
                        status.text = "Save failed — try again"
                    }
                }
            }.start()
        })
        // Build Compressed (150/82) + Small (100/70) in the
        // background, then show the rows. (P-H6): same rule as
        // Organize — a variant row appears ONLY when the variant
        // is actually smaller than the numbered file.
        val job = startPdfJob()
        Thread {
            val ts = System.currentTimeMillis()
            val compFile = File(hakunaaCacheDir(), "femilaa_numbered_comp_$ts.pdf")
            val smallFile = File(hakunaaCacheDir(), "femilaa_numbered_small_$ts.pdf")
            // (H7): same cancel/register/self-move rule as
            // Organize above, with the captured numberedSize.
            val compOk = try {
                PdfTools.compressSmart(
                    numbered, compFile, 150, 0.82f,
                    isCancelled = { !jobAlive(job) }
                ) >= 0 &&
                    compFile.exists() && compFile.length() > 0 &&
                    compFile.length() < numberedSize
            } catch (_: Throwable) { false }
            if (compOk) {
                if (!registerVariantResult(job, compFile, false)) {
                    moveUnsavedToCacheOrWarn(compFile)
                }
            } else {
                try { compFile.delete() } catch (_: Throwable) { }
            }
            if (!jobAlive(job)) return@Thread
            safeUi { if (jobAlive(job)) progressBar.progress = 1 }
            val smallOk = try {
                PdfTools.compressSmart(
                    numbered, smallFile, 100, 0.70f,
                    isCancelled = { !jobAlive(job) }
                ) >= 0 &&
                    smallFile.exists() && smallFile.length() > 0 &&
                    smallFile.length() < numberedSize
            } catch (_: Throwable) { false }
            if (smallOk) {
                if (!registerVariantResult(job, smallFile, false)) {
                    moveUnsavedToCacheOrWarn(smallFile)
                }
            } else {
                try { smallFile.delete() } catch (_: Throwable) { }
            }
            safeUi {
                if (!jobAlive(job) || genericOverlay == null) return@safeUi
                progressBar.progress = 2
                progressBox.visibility = View.GONE
                // (H7): files already tracked — see Organize.
                val pages = "$pageCount page(s)"
                var rowIdx = 0
                resultsBox.addView(buildPageNumbersRow(
                    "Original",
                    "${FileUtils.formatSize(numbered.length())}  •  $pages",
                    numbered, rowIdx++
                ))
                if (compOk) {
                    resultsBox.addView(buildPageNumbersRow(
                        "Compressed",
                        "${FileUtils.formatSize(compFile.length())}  •  $pages${savedPercentText(compFile)}",
                        compFile, rowIdx++
                    ))
                }
                if (smallOk) {
                    resultsBox.addView(buildPageNumbersRow(
                        "Small",
                        "${FileUtils.formatSize(smallFile.length())}  •  $pages${savedPercentText(smallFile)}",
                        smallFile, rowIdx++
                    ))
                }
                refreshSelection()
            }
        }.start()
    }

    // Delete Pages — NEW in v0.1.153 (Fix #26, replaces Extract
    // Text in the grid): pick a PDF, see every page as a real
    // thumbnail, tap the pages to delete, Delete N pages, save.
    private fun showDeletePagesScreen(input: File, total: Int) {
        val items = (0 until total).map { PdfTools.PageRef(input, it, 0) }.toMutableList()
        val root = newToolOverlay("Delete Pages")
        trackToolInput(input)
        currentToolKey = "delete"
        currentToolInput = input
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        root.addView(toolExplain("Tap the pages you want to delete. The rest stay exactly as they are."))
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@PdfToolsActivity, 3)
            clipToPadding = false
            setPadding(dp(4), dp(8), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        lateinit var adapter: PageGridAdapter
        lateinit var btnAction: TextView
        val status = toolStatusLine("No pages selected")
        // v0.1.364: selection locks while a delete runs — taps
        // during the background delete mutated the very set the
        // worker was reading and rewrote the status/button.
        var deleteRunning = false
        adapter = PageGridAdapter(items, false,
            onTap = tap@{ pos ->
                if (deleteRunning) return@tap
                if (adapter.selected.contains(pos)) adapter.selected.remove(pos)
                else adapter.selected.add(pos)
                adapter.notifyItemChanged(pos)
                val n = adapter.selected.size
                btnAction.text = if (n == 0) "Delete pages" else "Delete $n page${if (n == 1) "" else "s"}"
                status.text = if (n == 0) "No pages selected" else "$n page(s) selected to delete"
            },
            onAdd = null,
            // v0.1.198 Fix 1: red ✕ badges here only (Organize
            // keeps the blue ✓).
            deleteMode = true
        )
        grid.adapter = adapter
        root.addView(grid)
        root.addView(status)
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val btnBack = popupPillButton("Back", false) { attemptLeavePdf { dismissGenericOverlay() } }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        // (P-M3): run guard — see Rotate above.
        btnAction = popupPillButton("Delete pages", true) {
            if (deleteRunning) return@popupPillButton
            // Snapshot: the worker reads this set off-thread.
            val sel = adapter.selected.toSet()
            if (sel.isEmpty()) {
                status.text = "Tap pages to select them first"
                return@popupPillButton
            }
            if (sel.size >= items.size) {
                status.text = "Keep at least 1 page"
                return@popupPillButton
            }
            deleteRunning = true
            status.text = "Deleting ${sel.size} page(s)…"
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_deleted_${System.currentTimeMillis()}.pdf")
                    val removed = PdfTools.deletePages(input, out, sel.map { it + 1 }.toSet())
                    safeUi {
                        deleteRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (removed > 0) {
                            // v0.1.193: NO direct save — preview /
                            // result screen first (preview of the
                            // remaining pages + count + size);
                            // only its Save button publishes.
                            val remaining = total - removed
                            showPdfResultScreen(
                                "Delete Pages", out, remaining,
                                "$removed page(s) deleted • $remaining page(s) left"
                            )
                        } else {
                            status.text = "Delete failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { deleteRunning = false; status.text = "Delete failed — check the file and try again" }
                }
            }.start()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        bottomRow.addView(btnBack)
        bottomRow.addView(btnAction)
        root.addView(bottomRow)
    }

    // ------------------------------------------------------------------
    // Repair PDF (v0.1.148, new). Already per-tool pick.
    // ------------------------------------------------------------------

    private fun repairPdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                // A damaged PDF may not open at all — the repair
                // screen still opens so the user can try anyway.
                safeUi { showRepairScreen(input, info?.first ?: 0) }
            }.start()
        }
    }

    // Repair PDF — in-screen (v0.1.153, priority #1): the old flow
    // did everything with just a toast, no screen at all.
    private fun showRepairScreen(input: File, total: Int) {
        val root = newToolOverlay("Repair PDF")
        trackToolInput(input)
        currentToolKey = "repair"
        currentToolInput = input
        root.addView(toolFileLine(
            if (total > 0) "${input.name} • $total page(s)" else input.name
        ))
        val preview = toolPreviewBox()
        root.addView(preview)
        loadToolPreview(preview, input)
        root.addView(toolExplain("Fix a PDF that won't open. The file structure is rebuilt and saved as a new copy — your original is never changed."))
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)
        val status = toolStatusLine("")
        body.addView(status)
        // (P-M3): run guard — see Rotate above.
        var repairRunning = false
        root.addView(toolBottomRow("Repair") {
            if (repairRunning) return@toolBottomRow
            repairRunning = true
            status.text = "Repairing PDF…"
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_repaired_${System.currentTimeMillis()}.pdf")
                    val ok = PdfTools.repair(input, out)
                    val repairedTotal = PdfTools.pageInfo(out, 0)?.first ?: total
                    safeUi {
                        repairRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (ok) {
                            // v0.1.193: NO direct save — preview /
                            // result screen first; only its Save
                            // button publishes.
                            showPdfResultScreen("Repair PDF", out, repairedTotal, "Repaired")
                        } else {
                            status.text = "Could not repair — this file is too damaged"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { repairRunning = false; status.text = "Could not repair — this file is too damaged" }
                }
            }.start()
        })
    }


    // ------------------------------------------------------------------
    // Resize Pages (v0.1.148, new).
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Resize Pages (v0.1.152, Fix #15 + #16): the old version was a
    // plain AlertDialog whose RadioButtons all rendered selected
    // (Material3 radio drawables in this theme show the checked dot
    // on every button) and offered only A4/Letter. Rebuilt as a
    // professional teal dialog like the tool popups, with stateful
    // chips (exclusive by construction — no RadioButtons at all),
    // 9 page sizes (A4, Letter, A3, A5, Legal, Tabloid, Executive,
    // B5, Custom WxH in mm), orientation, and a fit choice.
    // Sizes are the real standard dimensions in PDF points.
    // ------------------------------------------------------------------

    private data class PageSize(val name: String, val wPt: Float, val hPt: Float)

    private val resizeSizes = listOf(
        PageSize("A4", 595f, 842f),
        PageSize("Letter", 612f, 792f),
        PageSize("A3", 842f, 1191f),
        PageSize("A5", 420f, 595f),
        PageSize("Legal", 612f, 1008f),
        PageSize("Tabloid", 792f, 1224f),
        PageSize("Executive", 522f, 756f),
        PageSize("B5", 499f, 709f),
        PageSize("Custom", 0f, 0f)
    )

    /** Selectable chip — teal filled when selected, white with a
     * grey border when not. Single-select by construction. */
    private fun resizeChip(text: String, selected: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(4), dp(10), dp(4), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                if (selected) {
                    setColor(getColor(R.color.femilaa_blue))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
            }
            setTextColor(if (selected) Color.WHITE else getColor(R.color.femilaa_text))
            setOnClickListener { onClick() }
        }
    }
    /** Restyle an option chip for its selected state (same look as
     * resizeChip at creation — teal fill when selected). */
    private fun paintChip(chip: TextView, selected: Boolean) {
        chip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            if (selected) {
                setColor(getColor(R.color.femilaa_blue))
            } else {
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
        }
        chip.setTextColor(if (selected) Color.WHITE else getColor(R.color.femilaa_text))
    }

    /** A self-managing single-select chip row. [onPick] fires with
     * the new index; the row restyles itself. */
    private fun optionChipRow(
        labels: List<String>, initial: Int, onPick: (Int) -> Unit
    ): LinearLayout {
        var selected = initial
        val chips = mutableListOf<TextView>()
        for ((i, label) in labels.withIndex()) {
            val chip = resizeChip(label, i == initial) {
                selected = i
                for (j in chips.indices) paintChip(chips[j], j == selected)
                onPick(i)
            }
            chips.add(chip)
        }
        return toolChipRow(chips)
    }


    // Resize Pages — in-screen (v0.1.153, priority #1): the
    // v0.1.152 teal dialog becomes a full-screen tool screen with
    // the same 9 sizes, orientation and fit options, plus a preview
    // at the top. Nothing else about the options changes.
    private fun resizePdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showResizeScreen(input, info.first)
                }
            }.start()
        }
    }

    // Resize Pages — REWORKED (v0.1.156, Fix #44): the v0.1.153
    // in-screen flow kept the OLD static preview (the original
    // page) and a "Resize" button that closed the screen before
    // saving. Now the preview is LIVE: the page is shown at the
    // NEW size — its frame aspect follows the picked size and
    // orientation, with the new dimensions labelled — and the
    // bottom button is a clear "Resize" that resizes, then shows
    // the preview/result screen (only its Save button publishes).
    private fun showResizeScreen(input: File, total: Int) {
        var selectedSize = 0 // A4
        var landscape = false
        var fitContent = true
        val root = newToolOverlay("Resize Pages")
        trackToolInput(input)
        currentToolKey = "resize"
        currentToolInput = input
        root.addView(toolFileLine("${input.name} • $total page(s)"))
        // Live preview: the first page rendered once, shown inside
        // a frame whose aspect matches the TARGET size. Changing
        // size / orientation / custom dimensions re-frames the same
        // page bitmap — what the resized page will look like
        // (content fitted, vector stays vector).
        val previewWrap = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(200)
            ).apply { topMargin = dp(12) }
        }
        val previewImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { gravity = Gravity.CENTER }
        }
        previewWrap.addView(previewImg)
        root.addView(previewWrap)
        val previewLabel = TextView(this).apply {
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(previewLabel)
        root.addView(toolExplain("Change every page to a new size. Vector and text content stays vector — nothing is rasterised."))
        // (P-H5): the rebuilt pages are Form XObjects — warn
        // BEFORE the user runs it, instead of silently dropping
        // annotations, links and form fields.
        root.addView(toolExplain("Note: annotations, links, outlines and form fields are not kept in the rebuilt PDF."))
        // Original page size (for the before/after label).
        var origW = 0f
        var origH = 0f
        // Refreshes the live preview when any option changes.
        // Assigned after the option views exist (it reads the
        // custom size fields); the chip handlers below call it
        // through this variable.
        var refreshResizePreview: () -> Unit = {}

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(card)
        root.addView(scroll)

        fun sectionLabel(text: String): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(AppTheme.text(Color.parseColor("#78909C")))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(12)
                    bottomMargin = dp(4)
                }
            }
        }
        fun chipRow(chips: List<TextView>): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2) }
            }
            for ((i, chip) in chips.withIndex()) {
                chip.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    if (i > 0) marginStart = dp(6)
                }
                row.addView(chip)
            }
            return row
        }

        card.addView(sectionLabel("Page size"))
        val sizeChips = mutableListOf<TextView>()
        val customBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(2)
            }
        }
        fun customEdit(hint: String): EditText {
            return EditText(this).apply {
                this.hint = hint
                inputType = InputType.TYPE_CLASS_NUMBER
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text))
                setHintTextColor(AppTheme.text(Color.parseColor("#90A4AE")))
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                layoutParams = LinearLayout.LayoutParams(
                    0, dp(44), 1f
                ).apply {
                    if (hint == "Height") marginStart = dp(8)
                }
            }
        }
        val etCustomW = customEdit("Width")
        val etCustomH = customEdit("Height")
        customBox.addView(etCustomW)
        customBox.addView(etCustomH)
        fun refreshSizeChips() {
            for (i in sizeChips.indices) {
                val chip = sizeChips[i]
                val selected = i == selectedSize
                chip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    if (selected) {
                        setColor(getColor(R.color.femilaa_blue))
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                }
                chip.setTextColor(if (selected) Color.WHITE else getColor(R.color.femilaa_text))
            }
            customBox.visibility = if (resizeSizes[selectedSize].name == "Custom") View.VISIBLE else View.GONE
        }
        for (i in resizeSizes.indices) {
            sizeChips.add(resizeChip(resizeSizes[i].name, i == selectedSize) {
                selectedSize = i
                refreshSizeChips()
                refreshResizePreview()
            })
        }
        for (rowStart in 0 until sizeChips.size step 3) {
            card.addView(chipRow(sizeChips.subList(rowStart, minOf(rowStart + 3, sizeChips.size))))
        }
        card.addView(customBox)

        card.addView(sectionLabel("Orientation"))
        val orientChips = mutableListOf<TextView>()
        fun refreshOrientChips() {
            val chips = listOf("Portrait" to !landscape, "Landscape" to landscape)
            for (i in chips.indices) {
                val chip = orientChips[i]
                val selected = chips[i].second
                chip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    if (selected) {
                        setColor(getColor(R.color.femilaa_blue))
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                }
                chip.setTextColor(if (selected) Color.WHITE else getColor(R.color.femilaa_text))
            }
        }
        orientChips.add(resizeChip("Portrait", true) {
            landscape = false
            refreshOrientChips()
            refreshResizePreview()
        })
        orientChips.add(resizeChip("Landscape", false) {
            landscape = true
            refreshOrientChips()
            refreshResizePreview()
        })
        card.addView(chipRow(orientChips))

        card.addView(sectionLabel("Content"))
        val fitChips = mutableListOf<TextView>()
        fun refreshFitChips() {
            val chips = listOf("Fit to page" to fitContent, "Keep size" to !fitContent)
            for (i in chips.indices) {
                val chip = fitChips[i]
                val selected = chips[i].second
                chip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    if (selected) {
                        setColor(getColor(R.color.femilaa_blue))
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                }
                chip.setTextColor(if (selected) Color.WHITE else getColor(R.color.femilaa_text))
            }
        }
        fitChips.add(resizeChip("Fit to page", true) {
            fitContent = true
            refreshFitChips()
            refreshResizePreview()
        })
        fitChips.add(resizeChip("Keep size", false) {
            fitContent = false
            refreshFitChips()
            refreshResizePreview()
        })
        card.addView(chipRow(fitChips))
        val status = toolStatusLine("")
        card.addView(status)

        /** Target page rectangle from the current options, or null
         * when Custom has an invalid size (10–1000 mm each side). */
        fun currentTarget(): PDRectangle? {
            val size = resizeSizes[selectedSize]
            if (size.name == "Custom") {
                val wMm = etCustomW.text.toString().trim().toFloatOrNull()
                val hMm = etCustomH.text.toString().trim().toFloatOrNull()
                if (wMm == null || hMm == null || wMm < 10f || hMm < 10f || wMm > 1000f || hMm > 1000f) return null
                val wPt = wMm * 72f / 25.4f
                val hPt = hMm * 72f / 25.4f
                return if (landscape) PDRectangle(hPt, wPt) else PDRectangle(wPt, hPt)
            }
            return if (landscape) PDRectangle(size.hPt, size.wPt) else PDRectangle(size.wPt, size.hPt)
        }
        refreshResizePreview = {
            val target = currentTarget()
            if (target == null) {
                previewLabel.text = "Enter a valid width and height (10–1000 mm)"
            } else {
                val aspect = target.width / target.height
                val wrapW = resources.displayMetrics.widthPixels - dp(32)
                val maxH = dp(200)
                var pw = wrapW
                var ph = (pw / aspect).toInt()
                if (ph > maxH) {
                    ph = maxH
                    pw = (ph * aspect).toInt()
                }
                previewImg.layoutParams = FrameLayout.LayoutParams(pw, ph).apply {
                    gravity = Gravity.CENTER
                }
                previewImg.requestLayout()
                val wMm = (target.width * 25.4f / 72f).toInt()
                val hMm = (target.height * 25.4f / 72f).toInt()
                val name = resizeSizes[selectedSize].name
                val orient = if (landscape) "Landscape" else "Portrait"
                val fit = if (fitContent) "Fit to page" else "Keep size"
                val orig = if (origW > 0f && origH > 0f) {
                    "\nOriginal: ${(origW * 25.4f / 72f).toInt()} × ${(origH * 25.4f / 72f).toInt()} mm"
                } else ""
                previewLabel.text = "New size: $name • $wMm × $hMm mm • $orient • $fit$orig"
            }
        }
        val sizeWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) { refreshResizePreview() }
        }
        etCustomW.addTextChangedListener(sizeWatcher)
        etCustomH.addTextChangedListener(sizeWatcher)
        refreshResizePreview()
        // Render the first page once; the live preview re-frames
        // the same bitmap for every option change.
        Thread {
            try {
                val info = PdfTools.pageInfo(input, 0)
                val thumb = PdfTools.renderFirstPageThumb(input, 720)
                safeUi {
                    if (genericOverlay == null) {
                        // (P-M14): the screen is gone — recycle
                        // instead of dropping the bitmap unrecycled.
                        try { thumb?.recycle() } catch (_: Throwable) { }
                        return@safeUi
                    }
                    if (info != null) {
                        origW = info.second
                        origH = info.third
                    }
                    if (thumb != null) {
                        genericOverlayBitmaps.add(thumb)
                        previewImg.setImageBitmap(thumb)
                    }
                    refreshResizePreview()
                }
            } catch (_: Throwable) { }
        }.start()

        // v0.1.193: "Resize" (no longer "Resize & Save") —
        // resize in a worker thread, then the preview/result
        // screen; only its Save button publishes.
        // (P-M3): run guard — see Rotate above.
        var resizeRunning = false
        root.addView(toolBottomRow("Resize") {
            if (resizeRunning) return@toolBottomRow
            val target = currentTarget()
            if (target == null) {
                toast("Enter a valid width and height (10–1000 mm)")
                return@toolBottomRow
            }
            val size = resizeSizes[selectedSize]
            val label = if (size.name == "Custom") {
                val wMm = etCustomW.text.toString().trim().toFloatOrNull() ?: 0f
                val hMm = etCustomH.text.toString().trim().toFloatOrNull() ?: 0f
                "Custom ${wMm.toInt()}×${hMm.toInt()}mm"
            } else size.name
            resizeRunning = true
            status.text = "Resizing to $label…"
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_resized_${System.currentTimeMillis()}.pdf")
                    val ok = PdfTools.resizePages(input, out, target, fitContent)
                    safeUi {
                        resizeRunning = false
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (ok) {
                            showPdfResultScreen(
                                "Resize Pages", out, total,
                                "New size: $label"
                            )
                        } else {
                            status.text = "Resize failed — check the file and try again"
                        }
                    }
                } catch (_: Throwable) {
                    safeUi { resizeRunning = false; status.text = "Resize failed — check the file and try again" }
                }
            }.start()
        })
    }

    // ------------------------------------------------------------------
    // Smart Compress results overlay (v0.1.149, like Image Smart).
    // 5 levels with REAL sizes, user picks one to save, plus a
    // Custom size section below (type a target size, e.g. 100 KB).
    // Full-screen overlay inside this activity — no new Activity.
    // ------------------------------------------------------------------

    /** Delayed large-PDF progress card controller (v0.1.350). */
    private class PdfProgressController(
        val cancelled: AtomicBoolean,
        val indeterminate: Boolean
    ) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var showRunnable: Runnable? = null
        var dialog: Dialog? = null
        var chip: TextView? = null
        var bar: ProgressBar? = null
        var percentView: TextView? = null
        var finished = false
        var latestPage = 0
        var latestTotalPages = 0
        var shownPercent = 0
    }

    private var activePdfProgress: PdfProgressController? = null

    /**
     * Large-PDF progress card (design
     * femilaa-pdf-progress-light-dark.png): shown ONLY if the
     * compress is still running after ~3 s — a small PDF goes
     * straight to its result with no popup flash. Page chip
     * shows the REAL page being processed; percent is honest
     * overall progress (monotonic, capped at 99 until done).
     * Exactly one Cancel: sets [cancelled], the worker stops
     * between pages/levels and deletes its temps, [onCancel]
     * restores the screen. Light/Dark blue PDF theme.
     */
    private fun startDelayedPdfProgress(
        job: Int,
        cancelled: AtomicBoolean,
        indeterminate: Boolean = false,
        // v0.1.352 (user: "progress bar fixed start anale
        // idhan varanum"): Custom passes 0 — bar fixed from
        // the very start of the run, no delay, no jump-in.
        delayMs: Long = 3000,
        onCancel: () -> Unit
    ): PdfProgressController {
        val controller = PdfProgressController(cancelled, indeterminate)
        activePdfProgress = controller
        val runnable = Runnable {
            if (controller.finished || cancelled.get() || !jobAlive(job)) {
                return@Runnable
            }
            showPdfProgressCard(controller, onCancel)
        }
        controller.showRunnable = runnable
        controller.handler.postDelayed(runnable, delayMs)
        return controller
    }

    private fun showPdfProgressCard(
        controller: PdfProgressController,
        onCancel: () -> Unit
    ) {
        if (controller.dialog?.isShowing == true) return
        val blue = getColor(R.color.femilaa_blue)
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(AppTheme.pick(Color.WHITE, 0xFF141A21.toInt()))
                setStroke(dp(1), AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val chip = TextView(this).apply {
            text = pdfProgressChipText(controller)
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(blue)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(AppTheme.pick(0xFFE3F2FD.toInt(), 0xFF16283F.toInt()))
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "Compressing PDF..."
            // v0.1.352: professional small size (was 24sp, too big).
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.pick(0xFF111827.toInt(), Color.WHITE))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        // v0.1.352: "Your original file is safe." removed
        // (user: vendam) — small pink heart + best message.
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        body.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_heart_pink)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        body.addView(TextView(this).apply {
            text = "I will give my best, don't worry."
            textSize = 13f
            setTextColor(AppTheme.pick(0xFF334155.toInt(), 0xFFE8ECEF.toInt()))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(7) }
        })
        val bar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = controller.shownPercent
            isIndeterminate = controller.indeterminate
            progressTintList = ColorStateList.valueOf(blue)
            progressBackgroundTintList = ColorStateList.valueOf(
                AppTheme.progressTrack(Color.parseColor("#E3EAF2"))
            )
            indeterminateTintList = ColorStateList.valueOf(blue)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(5)
            ).apply { topMargin = dp(18) }
        }
        val percent = TextView(this).apply {
            text = if (controller.indeterminate) {
                "Working…"
            } else {
                "${controller.shownPercent}%"
            }
            textSize = 14f
            setTextColor(blue)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        card.addView(chip)
        card.addView(title)
        card.addView(body)
        card.addView(bar)
        card.addView(percent)
        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setTextColor(blue)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.pick(Color.WHITE, 0xFF141A21.toInt()))
                setStroke(dp(1), blue)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(18) }
            setOnClickListener {
                controller.cancelled.set(true)
                finishPdfProgress(controller)
                onCancel()
            }
        }
        card.addView(cancelBtn)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        controller.dialog = dialog
        controller.chip = chip
        controller.bar = bar
        controller.percentView = percent
        dialog.show()
    }

    private fun pdfProgressChipText(controller: PdfProgressController): String =
        if (controller.latestTotalPages > 0) {
            "PAGE ${controller.latestPage} OF ${controller.latestTotalPages}"
        } else {
            // v0.1.352: not "LARGE PDF" — a small PDF must not
            // be labelled large before its page count is known.
            "COMPRESSING"
        }

    /** Worker-thread progress update; posts to the UI thread. */
    private fun updatePdfProgress(
        controller: PdfProgressController,
        page: Int,
        totalPages: Int,
        percent: Int
    ) {
        controller.handler.post {
            if (controller.finished) return@post
            controller.latestPage = page
            controller.latestTotalPages = totalPages
            controller.shownPercent = maxOf(
                controller.shownPercent, percent.coerceIn(0, 99)
            )
            controller.chip?.text = pdfProgressChipText(controller)
            if (!controller.indeterminate) {
                controller.bar?.progress = controller.shownPercent
                controller.percentView?.text = "${controller.shownPercent}%"
            }
        }
    }

    /** v0.1.352: show a truthful 100% before the result lands
     * (output only at completion). No-op if card never showed. */
    private fun completePdfProgress(controller: PdfProgressController) {
        if (controller.indeterminate) return
        controller.shownPercent = 100
        controller.bar?.progress = 100
        controller.percentView?.text = "100%"
    }

    private fun finishPdfProgress(controller: PdfProgressController) {
        controller.handler.post {
            controller.finished = true
            controller.showRunnable?.let {
                controller.handler.removeCallbacks(it)
            }
            try { controller.dialog?.dismiss() } catch (_: Throwable) { }
            controller.dialog = null
            if (activePdfProgress === controller) activePdfProgress = null
        }
    }

    /** Leaving a compress screen cancels its worker + card. */
    private fun cancelActivePdfProgress() {
        val controller = activePdfProgress ?: return
        controller.cancelled.set(true)
        finishPdfProgress(controller)
    }

    /** v0.1.352: while Smart levels compute — Save selected
     *  disabled, Custom size stays ENABLED (confirming it
     *  cancels Smart and starts Custom), Done stays VISIBLE
     *  but DISABLED (user correction: not removed; pressing
     *  it during process does nothing, no exit). Close +
     *  Done layout unchanged; Done enables after a result. */
    private fun updateSmartButtonGuard() {
        // v0.1.354: the guard covers a Custom run too — Done
        // stays VISIBLE but DISABLED and Save selected stays
        // disabled during Smart AND Custom processing, and
        // both enable again after the result.
        val busy = smartRunning || smartCustomRunning
        val saveEnabled = !busy && smartSelected >= 0
        smartBtnSave?.isEnabled = saveEnabled
        smartBtnSave?.alpha = if (saveEnabled) 1f else 0.45f
        smartBtnCustom?.isEnabled = true
        smartBtnCustom?.alpha = 1f
        smartBtnDone?.visibility = View.VISIBLE
        smartBtnDone?.isEnabled = !busy
        smartBtnDone?.alpha = if (busy) 0.45f else 1f
    }

    /** Inline card info (v0.1.352 approved design, no popup):
     *  percent top-right, Page A of B bottom-left, Large PDF
     *  note only when long/large. Heart row is static. */
    private fun refreshSmartInlineInfo() {
        tvSmartPercent?.text = "$smartLatestPercent%"
        if (smartLatestTotalPages > 0) {
            tvSmartPageInfo?.text =
                "Page $smartLatestPage of $smartLatestTotalPages"
            tvSmartPageInfo?.visibility = View.VISIBLE
        }
        tvSmartLargeInfo?.visibility =
            if (smartShowLargeInfo) View.VISIBLE else View.INVISIBLE
    }

    private fun finishSmartRunning() {
        smartRunning = false
        smartLargeInfoRunnable?.let {
            android.os.Handler(android.os.Looper.getMainLooper())
                .removeCallbacks(it)
        }
        smartLargeInfoRunnable = null
        // Result / empty / failed state: card extras hide, the
        // computing line carries the final message if needed.
        smartCardExtras?.visibility = View.GONE
        tvSmartPercent?.visibility = View.GONE
        updateSmartButtonGuard()
    }

    private fun showSmartResults(input: File) {
        if (smartOverlay != null) return
        trackToolInput(input)
        currentToolKey = "smart"
        currentToolInput = input
        smartInput = input
        smartOriginalSize = input.length()
        smartLevelFiles = mutableListOf()
        smartLevelMeta = mutableListOf()
        smartRows = mutableListOf()
        smartRowFiles = mutableListOf()
        smartSelected = -1
        smartCustomFile = null
        smartCustomSaveName = null
        smartPreviewBitmap = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_surface))
            // v0.1.151, Fix #7: the overlay sits above the activity's
            // insets, so it adds the status-bar height itself —
            // otherwise the header overlaps the status bar.
            // Fix #9: consume ALL touches — without this, taps on
            // blank space fall through to the menu cards underneath
            // and open other tools.
            setPadding(dp(16), statusBarHeightPx() + dp(16), dp(16), dp(16))
            // 2026-12-07: bottom bar above the nav bar
            // (3-button nav is tall — see StatusBar doc).
            StatusBar.applyNavigationBarBottomPadding(this, dp(16))
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeavePdf { dismissSmartOverlay() } }
        }
        val title = TextView(this).apply {
            text = "Smart Compress"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(title)
        root.addView(header)

        // v0.1.150: TOP PREVIEW (first page) like Image Smart.
        // v0.1.154, Fix #29: 170dp was far too tall — a portrait
        // page thumb is narrow, so most of the area was empty grey
        // and the 5 result rows were pushed into a scroll. 100dp
        // keeps the preview recognisable and reclaims the space.
        ivSmartPreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(100)
            ).apply { topMargin = dp(10) }
        }
        root.addView(ivSmartPreview)

        val fileLine = TextView(this).apply {
            text = "Original: ${input.name} • ${FileUtils.formatSize(smartOriginalSize)}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(fileLine)

        val resultsLabel = TextView(this).apply {
            text = "Results"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(resultsLabel)

        // v0.1.194, Fix 1: a real progress bar while the 5 levels
        // compute — a determinate bar + live level count, blue PDF
        // theme, instead of the bare "Computing 5 levels…" text.
        // The whole box hides once the rows arrive.
        // v0.1.352 approved inline card (no popup): soft-blue
        // card, "Computing level X of 5" + percent top row,
        // thin blue bar, Page A of B + Large PDF row, divider,
        // pink heart + best message. Text not too bold.
        val progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(AppTheme.pick(0xFFF0F6FE.toInt(), 0xFF16202E.toInt()))
                setStroke(dp(1), AppTheme.pick(
                    0xFFD6E6F8.toInt(), 0xFF24344A.toInt()))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvSmartComputing = TextView(this).apply {
            text = "Computing level 1 of 5"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvSmartPercent = TextView(this).apply {
            text = "0%"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_blue))
        }
        topRow.addView(tvSmartComputing)
        topRow.addView(tvSmartPercent)
        progressBox.addView(topRow)
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(getColor(R.color.femilaa_blue))
            progressBackgroundTintList = ColorStateList.valueOf(AppTheme.progressTrack(Color.parseColor("#E3EAF2")))
            // Thin bar — not too bold (user v0.1.352).
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(5)
            ).apply { topMargin = dp(10) }
        }
        progressBox.addView(progressBar)
        val extras = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val pageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        tvSmartPageInfo = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_blue))
            visibility = View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvSmartLargeInfo = TextView(this).apply {
            text = "Large PDF — please wait"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            visibility = View.INVISIBLE
        }
        pageRow.addView(tvSmartPageInfo)
        pageRow.addView(tvSmartLargeInfo)
        extras.addView(pageRow)
        extras.addView(View(this).apply {
            setBackgroundColor(AppTheme.pick(
                0xFFD6E6F8.toInt(), 0xFF24344A.toInt()))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(12) }
        })
        val heartRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        heartRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_heart_pink)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        heartRow.addView(TextView(this).apply {
            text = "I will give my best, don't worry."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(7) }
        })
        extras.addView(heartRow)
        progressBox.addView(extras)
        smartCardExtras = extras
        root.addView(progressBox)
        smartProgressBox = progressBox
        smartProgressBar = progressBar

        // v0.1.154, Fix #29: NO SCROLL — the old ScrollView let
        // the 5 result rows hide below the fold. The rows now
        // share this weight-1 box by weight (height 0, weight 1
        // in buildSmartResultRow), so all 5 always fit on one
        // screen on any phone. The bottom buttons stay pinned.
        smartResultsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(smartResultsBox)

        // Bottom buttons, top to bottom (v0.1.150, like Image
        // Smart): Save selected → Custom size → Close + Done.
        val btnSave = MaterialButton(this).apply {
            text = "Save selected"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(10) }
            setOnClickListener { saveSmartSelected() }
        }
        styleFilledButton(btnSave)
        smartBtnSave = btnSave
        root.addView(btnSave)

        val btnCustom = MaterialButton(this).apply {
            text = "Custom size"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(6) }
            setOnClickListener { showSmartCustomSizePopup() }
        }
        styleOutlineButton(btnCustom)
        smartBtnCustom = btnCustom
        root.addView(btnCustom)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val btnClose = MaterialButton(this).apply {
            text = "Close"
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { attemptLeavePdf { dismissSmartOverlay() } }
        }
        styleOutlineButton(btnClose)
        smartBtnClose = btnClose
        val btnDone = MaterialButton(this).apply {
            text = "Done"
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(8)
            }
            // v0.1.276: Done must NOT save — it is a direct exit
            // (mirrors Image Smart Done). "Save selected" above is
            // the only save path; the unsaved levels go to Cache
            // via dismissSmartOverlay (v0.1.257 global rule).
            // v0.1.352: disabled during process; guard too so
            // a press can never exit mid-compute.
            setOnClickListener {
                if (!smartRunning && !smartCustomRunning) {
                    dismissSmartOverlay()
                }
            }
        }
        styleFilledButton(btnDone)
        smartBtnDone = btnDone
        bottomRow.addView(btnClose)
        bottomRow.addView(btnDone)
        root.addView(bottomRow)

        findViewById<ViewGroup>(android.R.id.content).addView(root)
        smartOverlay = root

        // (P-H3): an abandoned Smart job must not paint rows (or
        // a progress update) after the user left.
        val job = startPdfJob()
        val smartCancelled = AtomicBoolean(false)
        smartCancelledRef = smartCancelled
        // v0.1.351: NO large-PDF popup on Smart Compress — the
        // info lives inline under the existing progress bar,
        // and only when the run is long or the PDF is large.
        smartRunning = true
        smartShowLargeInfo = false
        smartLatestPage = 0
        smartLatestTotalPages = 0
        smartLatestPercent = 0
        updateSmartButtonGuard()
        // v0.1.352 (user: "Large PDF text only large PDF, not
        // always"): the 3 s timer no longer shows the Large
        // PDF note — only a genuinely large PDF (>= 30 pages,
        // the existing v0.1.351 threshold, set in onProgress)
        // shows it. The row space stays reserved (INVISIBLE),
        // so the fixed bar never jumps.
        val largeInfoRunnable = Runnable {
            if (smartRunning && jobAlive(job) && smartOverlay != null) {
                refreshSmartInlineInfo()
            }
        }
        smartLargeInfoRunnable = largeInfoRunnable
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed(largeInfoRunnable, 3000)
        val worker = Thread {
            try {
                val thumb = PdfTools.renderFirstPageThumb(input, 480)
                // v0.1.194, Fix 1: show the preview as soon as the
                // thumb is ready — do not wait for the 5 levels.
                safeUi {
                    if (thumb != null && smartOverlay != null && jobAlive(job)) {
                        smartPreviewBitmap = thumb
                        ivSmartPreview?.setImageBitmap(thumb)
                    } else if (thumb != null) {
                        // (P-M14): the screen is gone — recycle
                        // instead of dropping the bitmap unrecycled.
                        try { thumb.recycle() } catch (_: Throwable) { }
                    }
                }
                val levels = PdfTools.compressSmartLevels(
                    input, hakunaaCacheDir(),
                    onLevelDone = { done, total ->
                        safeUi {
                            if (!jobAlive(job) || smartOverlay == null) {
                                return@safeUi
                            }
                            tvSmartComputing?.text =
                                "Computing level ${(done + 1).coerceAtMost(total)} of $total"
                            val levelPercent =
                                done * 100 / total.coerceAtLeast(1)
                            if (levelPercent > smartLatestPercent) {
                                smartLatestPercent =
                                    levelPercent.coerceAtMost(99)
                                smartProgressBar?.progress =
                                    smartLatestPercent
                            }
                            refreshSmartInlineInfo()
                        }
                    },
                    onProgress = { page, totalPages, percent ->
                        safeUi {
                            if (!jobAlive(job) || smartOverlay == null) {
                                return@safeUi
                            }
                            smartLatestPage = page
                            smartLatestTotalPages = totalPages
                            if (percent > smartLatestPercent) {
                                smartLatestPercent =
                                    percent.coerceIn(0, 99)
                            }
                            smartProgressBar?.progress =
                                smartLatestPercent
                            // Large PDF: show the inline info
                            // without waiting for the 3 s timer.
                            if (totalPages >= 30) {
                                smartShowLargeInfo = true
                            }
                            refreshSmartInlineInfo()
                        }
                    },
                    isCancelled = { smartCancelled.get() }
                )
                safeUi {
                    if (!jobAlive(job) || smartOverlay == null) {
                        return@safeUi
                    }
                    finishSmartRunning()
                    if (smartCancelled.get()) return@safeUi
                    smartLevelFiles = levels.map { it.file }.toMutableList()
                    smartLevelMeta = levels.map {
                        Triple(it.dpi, it.quality, it.size)
                    }.toMutableList()
                    // compressSmartLevels returns ONLY useful
                    // levels (saving >= 5%, adaptive stronger
                    // levels included); empty means no level
                    // could shrink this PDF by 5% or more.
                    if (levels.isEmpty()) {
                        smartProgressBar?.visibility = View.GONE
                        tvSmartComputing?.text = "Already optimized — even the strongest Smart settings couldn't shrink this PDF by 5% or more."
                        return@safeUi
                    }
                    smartProgressBox?.visibility = View.GONE
                    for (level in levels) {
                        val sizeText =
                            "${FileUtils.formatSize(level.size)} • saved ${smartSavedText(level.size)}"
                        val row = buildSmartResultRow(level.label, sizeText, level.file)
                        smartResultsBox?.addView(row)
                        smartRows.add(row)
                        smartRowFiles.add(level.file)
                    }
                    // Best label = DYNAMIC quality-first rule
                    // (2026-12-08; supersedes v0.1.194 fixed
                    // 150 DPI preference and the short-lived 2x
                    // rule, which landed Best just above Small
                    // at low 72 DPI quality because sizes drop
                    // steeply between levels). Best is the
                    // highest-quality 100+ DPI level that
                    // already saves a lot — tiers 70%, then
                    // 55%, 40%, 35% — so it never drops to
                    // 72 DPI when a sharper level already
                    // shrinks the file well, and never marks a
                    // weak-saving row Best. If only 72 DPI
                    // levels shrink the file usefully, Best is
                    // the highest-quality one saving >= 60%,
                    // else the balanced pick within 2x of the
                    // smallest. If no level saves >= 5%, Best
                    // = the smallest. Small = smallest file.
                    var smallestIdx = 0
                    for (i in levels.indices) {
                        if (levels[i].size < levels[smallestIdx].size) smallestIdx = i
                    }
                    // Small TAG index: on an exact size tie it
                    // belongs to the strongest (last) level, not
                    // the highest-quality row. (smallestIdx above
                    // stays first-tie: the Best fallback must keep
                    // the best quality among equal sizes.)
                    var smallTagIdx = smallestIdx
                    for (i in levels.indices) {
                        if (levels[i].size == levels[smallestIdx].size) smallTagIdx = i
                    }
                    val smallestSize = levels[smallestIdx].size
                    fun savesAtLeast(i: Int, pct: Int): Boolean =
                        levels[i].size <= smartOriginalSize * (100 - pct) / 100
                    var bestIdx = -1
                    if (levels.indices.any { savesAtLeast(it, 5) }) {
                        // Quality tiers: highest-quality 100+ DPI
                        // level reaching each saving tier.
                        for (tier in intArrayOf(70, 55, 40, 35)) {
                            val hit = levels.indices.firstOrNull {
                                levels[it].dpi >= 100 && savesAtLeast(it, tier)
                            }
                            if (hit != null) { bestIdx = hit; break }
                        }
                        if (bestIdx < 0) {
                            // Only 72 DPI levels shrink usefully:
                            // highest-quality one saving >= 60%,
                            // else balanced within 2x of smallest.
                            bestIdx = levels.indices.firstOrNull {
                                savesAtLeast(it, 60)
                            } ?: levels.indices.firstOrNull {
                                savesAtLeast(it, 5) &&
                                    levels[it].size <= smallestSize * 2
                            } ?: smallestIdx
                        }
                    } else {
                        bestIdx = smallestIdx
                    }
                    addSmartTag(smartRows[bestIdx], "Best", getColor(R.color.femilaa_blue))
                    // v0.1.260 (audit M-P5): when Best and Small
                    // land on the SAME row, the second tag used to
                    // overwrite the first (one shared pill) — the
                    // best row showed only "Small". Best wins.
                    if (smallTagIdx != bestIdx) {
                        addSmartTag(smartRows[smallTagIdx], "Small", 0xFF43A047.toInt())
                    }
                    // Default: the Best row (balanced pick), not
                    // the smallest.
                    selectSmartRow(bestIdx)
                }
            } catch (_: Throwable) {
                safeUi {
                    finishSmartRunning()
                    if (smartCancelled.get()) return@safeUi
                    if (!jobAlive(job) || smartOverlay == null) {
                        return@safeUi
                    }
                    smartProgressBar?.visibility = View.GONE
                    tvSmartComputing?.text = "Compress failed — check the file and try again"
                }
            }
        }
        smartThread = worker
        worker.start()
    }

    private fun buildSmartResultRow(label: String, sizeText: String, file: File?): LinearLayout {
        val density = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            // v0.1.154, Fix #29: height 0 + weight 1 — the 5 rows
            // share the results box height exactly, so nothing
            // scrolls and nothing hides below the fold.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            val outValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            foreground = getDrawable(outValue.resourceId)
        }
        row.setOnClickListener {
            val idx = smartRows.indexOf(row)
            if (idx >= 0) selectSmartRow(idx)
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvLabel = TextView(this).apply {
            text = label
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val tvSize = TextView(this).apply {
            text = sizeText
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        left.addView(tvLabel)
        left.addView(tvSize)
        // v0.1.194, Fix 2: the "Small" / "Best" tag pill sits on
        // the SIDE of the row (a direct child, vertically centred
        // by the row's CENTER_VERTICAL gravity), NOT below the
        // size text. Filled by showSmartResults once the levels
        // are computed; GONE until then.
        val tagPill = TextView(this).apply {
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            visibility = View.GONE
            // v0.1.259 (user 2026-12-04: "Best and Small Same style
            // la venum.. 2um same size a nu ensure"): Best and Small
            // share this ONE pill (same style already — solid fill,
            // white text, rounded corners); minWidth 52dp makes
            // them the SAME SIZE too (fits "Small", the longer word,
            // so "Best" stretches to match).
            minWidth = dp(52)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
        // v0.1.150: VIEW pill on every level — opens that result
        // PDF in the default viewer (Image Smart style).
        val viewPill = viewPillButton { if (file != null) viewPdf(file) }
        val check = TextView(this).apply {
            text = "✓"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_blue))
            visibility = View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        row.addView(left)
        row.addView(tagPill)
        row.addView(viewPill)
        row.addView(check)
        return row
    }

    /** v0.1.194: add a "Small" / "Best" tag pill to a Smart
     * result row — the tag pill is child 1 of the row
     * (left=0, tag=1, View pill=2, check=3), on the SIDE. */
    private fun addSmartTag(row: LinearLayout, text: String, bgColor: Int) {
        val pill = row.getChildAt(1) as? TextView ?: return
        pill.text = text
        pill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(AppTheme.bg(bgColor))
        }
        pill.visibility = View.VISIBLE
    }

    /** Saved-% text for a Smart result smaller than the
     * original. A real but tiny saving (< 0.5%) must never
     * render as "saved 0% smaller" — that reads as no saving
     * at all, worst on a Best row. */
    private fun smartSavedText(size: Long): String {
        if (smartOriginalSize > 0 && size < smartOriginalSize) {
            val pct = (1.0 - size.toDouble() / smartOriginalSize.toDouble()) * 100.0
            if (pct < 0.5) return "<1% smaller"
        }
        return FileUtils.savedPercent(smartOriginalSize, size)
    }

    private fun selectSmartRow(index: Int) {
        // Defence in depth: compressSmartLevels returns only
        // smaller levels, but a not-smaller file must never be
        // selected or saved even if one somehow reaches here.
        val file = smartRowFiles.getOrNull(index)
        if (file != null && smartOriginalSize > 0 && file.length() >= smartOriginalSize) {
            toast("This level is not smaller than the original")
            return
        }
        smartSelected = index
        updateSmartButtonGuard()
        val density = resources.displayMetrics.density
        for (i in smartRows.indices) {
            val row = smartRows[i]
            val selected = i == index
            row.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                if (selected) {
                    setColor(AppTheme.bg(0xFFF5F8FF.toInt()))
                    setStroke((2 * density).toInt(), getColor(R.color.femilaa_blue))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke((1 * density).toInt(), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
            }
            // v0.1.194: check is child 3 now (left=0, tag=1, View pill=2).
            val check = row.getChildAt(3) as TextView
            check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun saveSmartSelected() {
        // v0.1.351: never act before the levels are ready.
        if (smartRunning) {
            toast("Please wait — still computing")
            return
        }
        // (P-M15): double-tap guard.
        if (savingSmart) return
        if (smartSelected < 0 || smartSelected >= smartRowFiles.size) {
            toast("Pick a result first")
            return
        }
        val file = smartRowFiles[smartSelected] ?: run {
            toast("Pick a result first")
            return
        }
        if (!file.exists()) {
            toast("That result is gone — compute again")
            return
        }
        if (smartOriginalSize > 0 && file.length() >= smartOriginalSize) {
            toast("This level is not smaller than the original")
            return
        }
        savingSmart = true
        Thread {
            try {
                val savedUri = publishPdfUri(file)
                safeUi {
                    if (savedUri != null && smartOverlay == null) {
                        savingSmart = false
                        toast("Saved to Documents/Femilaa")
                    } else if (savedUri != null) {
                        savingSmart = false
                        dismissSmartOverlay()
                        showSavedPdfDialog(file, savedUri)
                    } else {
                        savingSmart = false
                        toast("Save failed — try again")
                    }
                }
            } catch (_: Throwable) {
                safeUi { savingSmart = false; toast("Save failed — try again") }
            }
        }.start()
    }

    /**
     * Custom size POPUP (v0.1.151): the "Custom size" button opens
     * this popup — type a target size and Smart finds the best
     * quality that fits. KB or MB (Fix #2). The result is shown
     * IN THIS POPUP with View + Save (Fix #3) — it is NOT added
     * to the 5 levels list below.
     */
    private fun showSmartCustomSizePopup() {
        // v0.1.352: Custom size opens even while Smart levels
        // compute. Closing/cancelling this dialog leaves the
        // Smart run completely unaffected; only confirming
        // Compress (runSmartCustomSize) replaces it.
        smartCustomDialog?.dismiss()
        smartCustomDialog = null
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        smartCustomDialog = dialog
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(20), dp(20), dp(20), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // v0.1.353 (approved v12): title + circle X share the
        // top row/centre line in the RESULT state. In the
        // Enter state the X is GONE and the title stays
        // centred exactly as before (Enter is SUPER — do not
        // change it).
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "Custom size"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        smartCustomTitle = title
        titleRow.addView(title)
        val closeX = TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text_secondary))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.pick(
                    Color.parseColor("#EEF2F5"),
                    Color.parseColor("#252D36")
                ))
            }
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { dialog.dismiss() }
        }
        smartCustomCloseX = closeX
        titleRow.addView(closeX)
        card.addView(titleRow)
        val hintText = TextView(this).apply {
            text = "Type a target size — Smart finds the best quality that fits in it."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        smartCustomHint = hintText
        card.addView(hintText)
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        etSmartCustomKb = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "e.g. 100"
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputRow.addView(etSmartCustomKb)
        // v0.1.151, Fix #2: KB / MB unit toggle.
        val unitRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        val unitPills = mutableListOf<TextView>()
        for (label in listOf("KB", "MB")) {
            val pill = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)
                ).apply { marginEnd = dp(4) }
                setOnClickListener {
                    smartCustomUnitMb = (label == "MB")
                    refreshUnitPills(unitPills)
                }
            }
            unitPills.add(pill)
            unitRow.addView(pill)
        }
        refreshUnitPills(unitPills)
        inputRow.addView(unitRow)
        smartCustomInputRow = inputRow
        smartCustomUnitPills = unitPills
        card.addView(inputRow)
        tvSmartCustomResult = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        card.addView(tvSmartCustomResult)
        // v0.1.353 (approved v12 result popup): "Your PDF is
        // ready" + Target pill, ORIGINAL -> RESULT size card,
        // "% smaller" + "Ready to save", View + Save. NO
        // input, NO KB/MB pills, NO progress bar, NO heart in
        // the result state. Existing Femilaa PDF colours only
        // (white/#171C22 card via AppTheme.bg, pdfPill blue).
        customResultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val readyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        readyRow.addView(TextView(this).apply {
            text = "Your PDF is ready"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        tvCustomTargetPill = TextView(this).apply {
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(pdfPillTextColor())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(AppTheme.pick(
                    Color.parseColor("#E3F2FD"),
                    Color.parseColor("#16283F")
                ))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        readyRow.addView(tvCustomTargetPill)
        customResultBox?.addView(readyRow)
        val sizeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(AppTheme.pick(
                    Color.parseColor("#EFF4F9"),
                    Color.parseColor("#0F141A")
                ))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        fun sizeLabel(text: String, color: Int, gravity: Int): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(color)
                this.gravity = gravity
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
        }
        val labelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        labelRow.addView(sizeLabel(
            "ORIGINAL",
            getColor(R.color.femilaa_text_secondary), Gravity.START
        ))
        labelRow.addView(TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.6f
            )
        })
        labelRow.addView(sizeLabel(
            "RESULT", pdfPillTextColor(), Gravity.END
        ))
        sizeCard.addView(labelRow)
        val valueRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        tvCustomOriginalSize = TextView(this).apply {
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.START
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        valueRow.addView(tvCustomOriginalSize)
        valueRow.addView(TextView(this).apply {
            text = "⟶"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(pdfPillTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.6f
            )
        })
        tvCustomResultSize = TextView(this).apply {
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.END
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        valueRow.addView(tvCustomResultSize)
        sizeCard.addView(valueRow)
        customResultBox?.addView(sizeCard)
        val smallerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        tvCustomSmaller = TextView(this).apply {
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.pick(
                Color.parseColor("#2E9E4F"),
                Color.parseColor("#3FB968")
            ))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        smallerRow.addView(tvCustomSmaller)
        tvCustomReadyLine = TextView(this).apply {
            text = "Ready to save"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        smallerRow.addView(tvCustomReadyLine)
        customResultBox?.addView(smallerRow)
        val customBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val btnView = popupPillButton("View", false) {
            smartCustomFile?.let { viewPdf(it) }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnSaveCustom = popupPillButton("Save", true) {
            saveSmartCustomFile()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        customBtnRow.addView(btnView)
        customBtnRow.addView(btnSaveCustom)
        customResultBox?.addView(customBtnRow)
        card.addView(customResultBox)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val btnClose = popupPillButton("Close", false) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnCompute = popupPillButton("Compress", true) {
            runSmartCustomSize()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(8)
            }
        }
        btnRow.addView(btnClose)
        btnRow.addView(btnCompute)
        smartCustomActionRow = btnRow
        card.addView(btnRow)
        dialog.setContentView(card)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // v0.1.352: dialog cancel/close/back/outside must NOT
        // touch a running Smart job — dismiss only clears the
        // popup refs below, never the worker or its state.
        // Dismissible in BOTH states without saving: the result
        // state has no visible Close button (user 2026-12-07 —
        // only View + Save), so system Back and tap-outside are
        // the leave-without-saving paths. Explicit, not default-
        // reliant.
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            smartCustomDialog = null
            customResultBox = null
            tvCustomResultSize = null
            smartCustomInputRow = null
            smartCustomUnitPills = emptyList()
            smartCustomActionRow = null
            smartCustomTitle = null
            smartCustomCloseX = null
            smartCustomHint = null
            tvCustomTargetPill = null
            tvCustomOriginalSize = null
            tvCustomSmaller = null
            tvCustomReadyLine = null
        }
        dialog.show()
    }

    private fun refreshUnitPills(pills: List<TextView>) {
        for ((i, pill) in pills.withIndex()) {
            val selected = (i == 1) == smartCustomUnitMb
            pill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                if (selected) {
                    setColor(pdfPillFilledColor())
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), pdfPillTextColor())
                }
            }
            pill.setTextColor(if (selected) Color.WHITE else pdfPillTextColor())
        }
    }

    private fun saveSmartCustomFile() {
        // (P-M3): double-tap guard — every tap used to start a fresh
        // save Thread. Validation runs BEFORE the flag is set, and
        // the flag is cleared first thing in every completion path,
        // so a failed save never leaves it stuck for the next Smart
        // session (this is a field, not a per-screen local).
        if (savingSmartCustom) return
        val file = smartCustomFile ?: return
        if (!file.exists()) {
            toast("That result is gone — compute again")
            return
        }
        // Defence in depth: compressSmartToTarget only returns
        // a smaller file, but the never-bigger rule is enforced
        // at every save door, Custom included.
        if (smartOriginalSize > 0 && file.length() >= smartOriginalSize) {
            toast("This result is not smaller than the original")
            return
        }
        savingSmartCustom = true
        smartCustomDialog?.dismiss()
        // v0.1.354: save as "originalname_target_10mb.pdf".
        // The cache file itself keeps its temp name; View
        // opens that same file, Save publishes it under this
        // name (MediaStore/legacy auto-number a duplicate).
        val saveName = smartCustomSaveName ?: file.name
        Thread {
            try {
                val savedUri = publishPdfUri(file, saveName)
                safeUi {
                    savingSmartCustom = false
                    if (savedUri != null && smartOverlay == null) {
                        toast("Saved to Documents/Femilaa")
                    } else if (savedUri != null) {
                        dismissSmartOverlay()
                        showSavedPdfDialog(
                            file, savedUri, displayName = saveName
                        )
                    } else {
                        toast("Save failed — try again")
                    }
                }
            } catch (_: Throwable) {
                safeUi { savingSmartCustom = false; toast("Save failed — try again") }
            }
        }.start()
    }

    private fun runSmartCustomSize() {
        // One Custom run only — a second Compress tap while
        // one is running never starts another run.
        if (smartCustomRunning) {
            toast("Please wait — still computing")
            return
        }
        val input = smartInput ?: return
        val value = etSmartCustomKb?.text?.toString()?.trim()?.toIntOrNull()
        if (value == null || value <= 0) {
            // Invalid input: Smart run (if any) continues.
            toast("Type a size, e.g. 100")
            return
        }
        // v0.1.151, Fix #2: KB or MB (1 MB = 1024 KB).
        val unitLabel = if (smartCustomUnitMb) "MB" else "KB"
        val mult = if (smartCustomUnitMb) 1024L * 1024L else 1024L
        val targetBytes = value.toLong() * mult
        if (targetBytes >= smartOriginalSize) {
            // No Custom run starts, so Smart keeps running.
            tvSmartCustomResult?.text = "Already smaller than $value $unitLabel — no need to compress"
            return
        }
        // v0.1.352: confirmed Custom replaces a running Smart
        // job — cancel it fully (worker deletes its temps,
        // generation bump stops it painting), clear its state,
        // and the Custom worker joins the Smart thread before
        // encoding so the two never overlap. If Smart already
        // finished, its levels stay and their real sizes pick
        // the single Custom encode level.
        val replacedSmart = smartRunning
        val smartWorkerToJoin = if (replacedSmart) smartThread else null
        if (replacedSmart) {
            smartCancelledRef?.set(true)
            finishSmartRunning()
            smartProgressBar?.visibility = View.GONE
            tvSmartComputing?.text =
                "Smart levels cancelled — Custom size selected"
            smartLevelFiles = mutableListOf()
            smartLevelMeta = mutableListOf()
            smartSelected = -1
            updateSmartButtonGuard()
        }
        val knownSizes = smartLevelMeta.toList()
        smartCustomSaveName = CustomTargetMath.customTargetFileName(
            input.name, value, smartCustomUnitMb
        )
        smartCustomRunning = true
        updateSmartButtonGuard()
        tvSmartCustomResult?.text = "Computing…"
        customResultBox?.visibility = View.GONE
        val job = startPdfJob()
        val customCancelled = AtomicBoolean(false)
        val customProgress = startDelayedPdfProgress(
            job, customCancelled, delayMs = 0
        ) {
            smartCustomRunning = false
            updateSmartButtonGuard()
            if (smartCustomDialog != null) {
                tvSmartCustomResult?.text = "Cancelled — tap Compress to try again"
            }
            toast("Compress cancelled")
        }
        // The popup this run belongs to: if the user dismisses it
        // mid-compute and reopens Custom size, the reopened popup
        // must start fresh in the input state — this run's result
        // must not land in it (user 2026-12-07).
        val dialogAtStart = smartCustomDialog
        Thread {
            try {
                // No overlap: wait for the cancelled Smart worker
                // to stop and delete its temps first.
                try { smartWorkerToJoin?.join() } catch (_: Throwable) { }
                if (customCancelled.get()) {
                    finishPdfProgress(customProgress)
                    safeUi {
                        smartCustomRunning = false
                        updateSmartButtonGuard()
                    }
                    return@Thread
                }
                // v0.1.354: ONE encode pass, page counter
                // 1..N once, landing slightly below target
                // (see PdfTools). Progress card itself is
                // unchanged (SUPER).
                val result = PdfTools.compressSmartToTarget(
                    input, hakunaaCacheDir(), targetBytes,
                    onProgress = { page, totalPages, percent ->
                        updatePdfProgress(customProgress, page, totalPages, percent)
                    },
                    isCancelled = { customCancelled.get() },
                    knownSizes = knownSizes
                )
                safeUi {
                    smartCustomRunning = false
                    updateSmartButtonGuard()
                    if (!jobAlive(job) || smartOverlay == null) {
                        finishPdfProgress(customProgress)
                        return@safeUi
                    }
                    if (customCancelled.get()) {
                        finishPdfProgress(customProgress)
                        return@safeUi
                    }
                    // Output only at completion: show 100% first
                    // when the progress card is on screen.
                    val cardShown =
                        customProgress.dialog?.isShowing == true
                    if (cardShown) completePdfProgress(customProgress)
                    val showResult = Runnable {
                    finishPdfProgress(customProgress)
                    if (!jobAlive(job) || smartOverlay == null) {
                        return@Runnable
                    }
                    if (customCancelled.get()) return@Runnable
                    val f = result.file
                    if (f == null) {
                        if (smartCustomDialog === dialogAtStart) {
                            tvSmartCustomResult?.text = "Could not shrink this PDF at all"
                        }
                        return@Runnable
                    }
                    // Record the result even if its popup was
                    // dismissed mid-compute: dismissSmartOverlay
                    // then moves it to Cache (global unsaved ->
                    // Cache rule) instead of stranding it.
                    smartCustomFile?.let { old ->
                        // v0.1.260 (audit L-P2): recomputing used
                        // to DELETE the previous custom result —
                        // move it to Cache instead, per the global
                        // unsaved -> Cache rule.
                        if (old != f && !publishedUris.containsKey(old)) {
                            moveUnsavedToCache(old)
                        }
                    }
                    smartCustomFile = f
                    // UI writes only into the popup this run
                    // started in — a reopened popup stays fresh.
                    if (smartCustomDialog !== dialogAtStart) return@Runnable
                    // v0.1.353 (approved v12): result state —
                    // title left + circle X on the same top
                    // row, hint/input/KB-MB/action rows GONE
                    // (no Enter option in the result popup),
                    // target pill + original/result sizes +
                    // actual % smaller. Honest floor case:
                    // same layout, right line reads "Smallest
                    // possible" instead of "Ready to save".
                    smartCustomTitle?.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    smartCustomCloseX?.visibility = View.VISIBLE
                    smartCustomHint?.visibility = View.GONE
                    tvSmartCustomResult?.visibility = View.GONE
                    smartCustomInputRow?.visibility = View.GONE
                    smartCustomActionRow?.visibility = View.GONE
                    etSmartCustomKb?.clearFocus()
                    tvCustomTargetPill?.text = "Target : $value $unitLabel"
                    tvCustomOriginalSize?.text =
                        FileUtils.formatSize(smartOriginalSize)
                    tvCustomResultSize?.text =
                        FileUtils.formatSize(result.size)
                    val smallerPct = if (smartOriginalSize > 0) {
                        Math.round(
                            (1.0 - result.size.toDouble() /
                                smartOriginalSize.toDouble()) * 100.0
                        ).toInt()
                    } else 0
                    tvCustomSmaller?.text = if (smallerPct <= 0) {
                        "<1% smaller"
                    } else {
                        "$smallerPct% smaller"
                    }
                    tvCustomReadyLine?.text = if (result.reached) {
                        "Ready to save"
                    } else {
                        "Smallest possible"
                    }
                    customResultBox?.visibility = View.VISIBLE
                    // v0.1.354: result popup professional width
                    // with side margin — it touched both screen
                    // edges. 20dp each side, the same margin
                    // the Leave/tool popups use (outer wrapper
                    // padding). Enter state is unchanged; only
                    // the result state narrows. Big-font text
                    // wraps inside the card, never clips at the
                    // screen edge.
                    smartCustomDialog?.window?.setLayout(
                        resources.displayMetrics.widthPixels - dp(40),
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    }
                    if (cardShown) {
                        android.os.Handler(
                            android.os.Looper.getMainLooper()
                        ).postDelayed(showResult, 400)
                    } else {
                        showResult.run()
                    }
                }
            } catch (_: Throwable) {
                finishPdfProgress(customProgress)
                safeUi {
                    smartCustomRunning = false
                    updateSmartButtonGuard()
                    if (customCancelled.get()) return@safeUi
                    if (smartCustomDialog === dialogAtStart) {
                        tvSmartCustomResult?.text = "Custom size failed — try again"
                    }
                }
            }
        }.start()
    }

    private fun dismissSmartOverlay() {
        val overlay = smartOverlay ?: return
        // v0.1.351: Close / Done / ✕ / Back during computing
        // cancels the worker; it stops between pages/levels and
        // deletes its temps, and never paints after this.
        smartCancelledRef?.set(true)
        smartRunning = false
        smartLargeInfoRunnable?.let {
            android.os.Handler(android.os.Looper.getMainLooper())
                .removeCallbacks(it)
        }
        smartLargeInfoRunnable = null
        cancelActivePdfProgress()
        // (P-H3/P-M6a/P-M1): same as dismissGenericOverlay.
        cancelPdfJobs()
        releaseToolInputs()
        currentToolKey = null
        currentToolInput = null
        findViewById<ViewGroup>(android.R.id.content).removeView(overlay)
        smartOverlay = null
        smartPreviewBitmap?.recycle()
        smartPreviewBitmap = null
        ivSmartPreview = null
        // v0.1.257 (global unsaved -> Cache rule, user
        // 2026-12-03 20:23 IST): unsaved Smart levels go to the
        // Cache tab so the user can come back to them — NOT
        // deleted. Uses the shared moveUnsavedToCache helper.
        // The saved level (in publishedUris) is NOT moved — it
        // lives in Files.
        var smartCacheMoveFailed = false
        for (f in smartLevelFiles) {
            if (!publishedUris.containsKey(f)) {
                // Defence in depth: only smaller levels are
                // returned, but a not-smaller file must never be
                // kept — deleting it here stops a bigger-than-
                // original file reaching Cache via Done/Close/Back.
                if (smartOriginalSize > 0 && f.length() >= smartOriginalSize) {
                    try { f.delete() } catch (_: Throwable) { }
                } else if (!moveUnsavedToCacheOrWarn(f)) smartCacheMoveFailed = true
            }
        }
        smartCustomFile?.let { f ->
            if (!publishedUris.containsKey(f)) {
                if (smartOriginalSize > 0 && f.length() >= smartOriginalSize) {
                    try { f.delete() } catch (_: Throwable) { }
                } else if (!moveUnsavedToCacheOrWarn(f)) smartCacheMoveFailed = true
            }
        }
        if (smartCacheMoveFailed) toast("Couldn't move an unsaved file to Cache")
        smartLevelFiles = mutableListOf()
        smartRows = mutableListOf()
        smartRowFiles = mutableListOf()
        smartSelected = -1
        smartCustomFile = null
        smartCustomSaveName = null
        smartCustomDialog = null
        customResultBox = null
        tvCustomResultSize = null
        tvSmartComputing = null
        smartProgressBar = null
        smartProgressBox = null
        tvSmartPageInfo = null
        tvSmartLargeInfo = null
        tvSmartPercent = null
        smartCardExtras = null
        smartBtnSave = null
        smartBtnCustom = null
        smartBtnClose = null
        smartBtnDone = null
        smartThread = null
        smartCustomRunning = false
        smartLevelMeta = mutableListOf()
        smartCancelledRef = null
        smartResultsBox = null
        tvSmartCustomResult = null
        etSmartCustomKb = null
        smartCustomInputRow = null
        smartCustomUnitPills = emptyList()
        smartCustomActionRow = null
        smartCustomTitle = null
        smartCustomCloseX = null
        smartCustomHint = null
        tvCustomTargetPill = null
        tvCustomOriginalSize = null
        tvCustomSmaller = null
        tvCustomReadyLine = null
        smartInput = null
    }

    // ------------------------------------------------------------------
    // Sign PDF overlay (v0.1.148, new). Full-screen overlay inside
    // this activity — no new Activity, no Manifest change.
    // ------------------------------------------------------------------

    private fun signPdf() {
        pickPdfThen { input ->
            Thread {
                val info = PdfTools.pageInfo(input, 0)
                safeUi {
                    if (info == null) toast("Could not open this PDF")
                    else showSignScreen(input, info.first, info.second, info.third)
                }
            }.start()
        }
    }

    // Sign PDF — iLovePDF-style rebuild (v0.1.153, Fix #23). The old
    // flow stamped the signature at a fixed bottom position without
    // ever showing the page (the user rightly asked: how can you
    // sign a PDF you can't open?). Now: (1) the PDF page is shown
    // accurately, with a thumbnail strip for multi-page PDFs;
    // (2) the Sign PDF button opens a signature pad (draw, pen
    // colour, archive, delete, done); (3) the drawn signature is
    // placed ON the page preview — drag it anywhere, resize with
    // the slider — and Save stamps it at exactly that spot.
    // (P-H2): firstPageW/H come from the caller, which already
    // loaded pageInfo at pick time — page 0 then needs no
    // document load at all, on any thread.
    private fun showSignScreen(input: File, total: Int, firstPageW: Float = 0f, firstPageH: Float = 0f) {
        signInput = input
        signPageIndex = 0
        signPageTotal = total
        signArchive = false
        val root = newToolOverlay("Sign PDF")
        trackToolInput(input)
        currentToolKey = "sign"
        currentToolInput = input
        // v0.1.259 (user 2026-12-04 09:42 IST: "And intha page
        // laa.. Mela File name theva ila la"): the file name is NOT
        // needed on the draw pad page — hide it while the pad is
        // open, show it again when the pad closes (Done / X /
        // Back). Kept as a reference for that.
        val signFileLine = toolFileLine("${input.name} • $total page(s)")
        root.addView(signFileLine)
        // btnSign is used by the pad Done handler, created before
        // the bottom row — declare it up front (nullable local).
        var btnSign: TextView? = null
        // v0.1.193: Done button (confirms the placed signatures)
        // — same up-front pattern as btnSign.
        var btnDone: TextView? = null
        // v0.1.193: bottom row (Back + Save) — declared up front
        // so the pad Done handler can show it again after drawing.
        var signBottomRow: LinearLayout? = null
        // seekSize is created with the slider, after the stage —
        // the signature-overlay helpers above it need the reference
        // up front (nullable local, same pattern as btnSign).
        var seekSize: SeekBar? = null

        // Page stage: the page preview (exact aspect) with the
        // signature overlaid on top of it, draggable.
        val stageOuter = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
        }
        val pageFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
            }
        }
        stageOuter.addView(pageFrame)
        root.addView(stageOuter)
        val pageIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        pageFrame.addView(pageIv)
        // Placed signatures (v0.1.156, Fix #46 + #47): MULTIPLE
        // signatures, each with geometry in PDF points on its own
        // page. Points survive page switches and give the slider
        // and the stamp one true size. The old single-signature
        // frame-pixel state (sigX/sigY/sigW/sigH + one sigIv) is
        // gone: it kept the slider and the stamp disagreeing —
        // the v0.1.155 signature came out huge and the slider
        // could not shrink it (Fix #46).
        data class PlacedSig(
            val bitmap: Bitmap,
            val page: Int,
            val pageW: Float,
            val pageH: Float,
            var xPt: Float, // from left, PDF points
            var yPt: Float, // from bottom, PDF points
            var wPt: Float,
            var hPt: Float,
            var view: ImageView? = null,
            var handle: View? = null,
            // v0.1.256: X button on the selected signature's box
            // (user 2026-12-03 19:32 IST: "antha select box la X
            // symbol venum.. Remove pana") — taps remove it.
            var deleteBtn: View? = null
        )
        val placedSigs = mutableListOf<PlacedSig>()
        var selectedSig: PlacedSig? = null
        var syncingSlider = false
        // Signature geometry, in pageFrame pixels.
        var frameW = 0
        var frameH = 0

        /** Points -> frame pixels for a signature on the current page. */
        fun sigFrameRect(sig: PlacedSig): android.graphics.RectF {
            val sx = frameW / sig.pageW
            val sy = frameH / sig.pageH
            val x = sig.xPt * sx
            val w = sig.wPt * sx
            val h = sig.hPt * sy
            val y = frameH - (sig.yPt + sig.hPt) * sy
            return android.graphics.RectF(x, y, x + w, y + h)
        }

        /** Teal outline marking the selected signature. */
        fun selectedSigBorder(): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setStroke(dp(2), getColor(R.color.femilaa_blue))
            }
        }

        /** Move the size slider to match the selected signature
         * (programmatic change — guarded so it does not resize). */
        fun syncSizeSlider() {
            val sb = seekSize ?: return
            val sig = selectedSig ?: return
            syncingSlider = true
            sb.progress = (((sig.wPt / sig.pageW) - 0.10f) / 0.80f * 150f).toInt().coerceIn(0, 150)
            syncingSlider = false
        }

        /** Drag the resize handle (bottom-right corner of the
         * selected signature): grows/shrinks it, keeping its
         * aspect, inside the page. */
        fun resizeSig(sig: PlacedSig, handle: View, event: MotionEvent): Boolean {
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_MOVE -> {
                    val iv = sig.view ?: return true
                    val params = iv.layoutParams as FrameLayout.LayoutParams
                    val hp = handle.layoutParams as FrameLayout.LayoutParams
                    val aspect = sig.bitmap.height.toFloat() / sig.bitmap.width.toFloat()
                    val frameX = hp.leftMargin + dp(14) + event.x
                    var newW = (frameX - params.leftMargin).coerceIn(dp(40).toFloat(), frameW.toFloat())
                    var newH = newW * aspect
                    if (params.topMargin + newH > frameH) {
                        newH = (frameH - params.topMargin).toFloat().coerceAtLeast(1f)
                        newW = newH / aspect
                    }
                    params.width = newW.toInt()
                    params.height = newH.toInt()
                    iv.layoutParams = params
                    val sx = frameW / sig.pageW
                    val sy = frameH / sig.pageH
                    sig.wPt = newW / sx
                    sig.hPt = newH / sy
                    hp.leftMargin = (params.leftMargin + newW - dp(14)).toInt()
                    hp.topMargin = (params.topMargin + newH - dp(14)).toInt()
                    handle.layoutParams = hp
                    // X button stays on the top-right corner.
                    sig.deleteBtn?.let { b ->
                        val bp = b.layoutParams as FrameLayout.LayoutParams
                        bp.leftMargin = (params.leftMargin + newW - dp(14)).toInt()
                        bp.topMargin = (params.topMargin - dp(14)).toInt()
                        b.layoutParams = bp
                    }
                    syncSizeSlider()
                    true
                }
                else -> true
            }
        }

        /** Little corner handle on the selected signature. */
        fun addResizeHandle(sig: PlacedSig) {
            val iv = sig.view ?: return
            val params = iv.layoutParams as FrameLayout.LayoutParams
            val handle = TextView(this).apply {
                text = "↘"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(getColor(R.color.femilaa_blue))
                }
            }
            handle.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28)).apply {
                leftMargin = (params.leftMargin + params.width - dp(14)).toInt()
                topMargin = (params.topMargin + params.height - dp(14)).toInt()
            }
            handle.setOnTouchListener { _, event -> resizeSig(sig, handle, event) }
            pageFrame.addView(handle)
            sig.handle = handle
        }

        /** "Add Sign" before the first signature, "Add signature"
         * after — so adding another one is obvious (Fix #47).
         * v0.1.256 (user 2026-12-03 19:35 IST: "Sign pdf name
         * aa... Add Sign nu mathitu") — the button was "Sign PDF".
         * v0.1.193: the Done button only shows once a signature
         * is placed (it confirms the signing). */
        // Declared here (before removeSig/addDeleteButton):
        // Kotlin local functions must be declared before use —
        // removeSig calls this, addDeleteButton calls removeSig.
        fun updateSignButton() {
            btnSign?.text = if (placedSigs.isEmpty()) "Add Sign" else "Add signature"
            btnDone?.visibility = if (placedSigs.isEmpty()) View.GONE else View.VISIBLE
        }

        /** Remove a placed signature (via the X button): drop it
         * from the list, remove its view + resize handle + X
         * button, clear the selection, refresh the button. */
        fun removeSig(sig: PlacedSig) {
            placedSigs.remove(sig)
            sig.view?.let { pageFrame.removeView(it) }
            sig.handle?.let { pageFrame.removeView(it) }
            sig.deleteBtn?.let { pageFrame.removeView(it) }
            sig.view = null
            sig.handle = null
            sig.deleteBtn = null
            // v0.1.260 (audit M-P11): a removed signature is gone
            // for good — recycle its bitmap now instead of waiting
            // for dismiss (and drop it from the tracked list so
            // dismiss does not recycle it twice).
            genericOverlayBitmaps.remove(sig.bitmap)
            try { sig.bitmap.recycle() } catch (_: Throwable) { }
            if (selectedSig == sig) selectedSig = null
            updateSignButton()
            syncSizeSlider()
        }

        /** X button on the selected signature's box (v0.1.256) —
         * top-right corner, red circle, 28dp like the resize
         * handle. Tap it to REMOVE that signature. */
        fun addDeleteButton(sig: PlacedSig) {
            val iv = sig.view ?: return
            val params = iv.layoutParams as FrameLayout.LayoutParams
            val btn = TextView(this).apply {
                text = "✕"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(AppTheme.bg(Color.parseColor("#D32F2F")))
                }
            }
            btn.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28)).apply {
                leftMargin = (params.leftMargin + params.width - dp(14)).toInt()
                topMargin = (params.topMargin - dp(14)).toInt()
            }
            btn.setOnClickListener { removeSig(sig) }
            pageFrame.addView(btn)
            sig.deleteBtn = btn
        }

        /** Select a signature (light update: border + handle only —
         * never rebuilds the views mid-drag). */
        fun selectSig(sig: PlacedSig?) {
            selectedSig = sig
            for (s in placedSigs) {
                if (s.page != signPageIndex) continue
                val iv = s.view ?: continue
                iv.background = if (s == sig) selectedSigBorder() else null
                if (s == sig) {
                    if (s.handle == null) addResizeHandle(s)
                    if (s.deleteBtn == null) addDeleteButton(s)
                } else {
                    s.handle?.let { pageFrame.removeView(it) }
                    s.handle = null
                    s.deleteBtn?.let { pageFrame.removeView(it) }
                    s.deleteBtn = null
                }
            }
            syncSizeSlider()
        }

        /** Drag a placed signature anywhere on the page. Tapping
         * one also selects it (so the slider resizes that one). */
        fun dragSig(sig: PlacedSig, iv: ImageView, event: MotionEvent): Boolean {
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    selectSig(sig)
                    iv.tag = Pair(event.x, event.y)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val off = iv.tag as? Pair<Float, Float> ?: return true
                    val params = iv.layoutParams as FrameLayout.LayoutParams
                    val newX = (params.leftMargin + event.x - off.first).coerceIn(0f, (frameW - params.width).toFloat().coerceAtLeast(0f))
                    val newY = (params.topMargin + event.y - off.second).coerceIn(0f, (frameH - params.height).toFloat().coerceAtLeast(0f))
                    params.leftMargin = newX.toInt()
                    params.topMargin = newY.toInt()
                    iv.layoutParams = params
                    val sx = frameW / sig.pageW
                    val sy = frameH / sig.pageH
                    sig.xPt = newX / sx
                    sig.yPt = (frameH - (newY + params.height)) / sy
                    sig.handle?.let { h ->
                        val hp = h.layoutParams as FrameLayout.LayoutParams
                        hp.leftMargin = (newX + params.width - dp(14)).toInt()
                        hp.topMargin = (newY + params.height - dp(14)).toInt()
                        h.layoutParams = hp
                    }
                    // X button rides the top-right corner with it.
                    sig.deleteBtn?.let { b ->
                        val bp = b.layoutParams as FrameLayout.LayoutParams
                        bp.leftMargin = (newX + params.width - dp(14)).toInt()
                        bp.topMargin = (newY - dp(14)).toInt()
                        b.layoutParams = bp
                    }
                    true
                }
                else -> true
            }
        }

        /** Rebuild the signature overlays on the current page:
         * one draggable ImageView per placed signature on this
         * page, teal border + resize handle on the selected one. */
        fun refreshSignOverlays() {
            for (sig in placedSigs) {
                sig.view?.let { pageFrame.removeView(it) }
                sig.handle?.let { pageFrame.removeView(it) }
                sig.deleteBtn?.let { pageFrame.removeView(it) }
                sig.view = null
                sig.handle = null
                sig.deleteBtn = null
            }
            if (frameW <= 0) return
            for (sig in placedSigs) {
                if (sig.page != signPageIndex) continue
                val r = sigFrameRect(sig)
                val iv = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_XY
                    setImageBitmap(sig.bitmap)
                }
                iv.layoutParams = FrameLayout.LayoutParams(
                    r.width().toInt().coerceAtLeast(1),
                    r.height().toInt().coerceAtLeast(1)
                ).apply {
                    leftMargin = r.left.toInt()
                    topMargin = r.top.toInt()
                }
                iv.background = if (sig == selectedSig) selectedSigBorder() else null
                iv.setOnTouchListener { _, event -> dragSig(sig, iv, event) }
                pageFrame.addView(iv)
                sig.view = iv
                if (sig == selectedSig) addResizeHandle(sig)
                if (sig == selectedSig) addDeleteButton(sig)
            }
            syncSizeSlider()
        }

        /** Place a freshly drawn (or saved) signature on the
         * current page. Default size is 30% of the page width
         * (the old 45% came out huge, Fix #46); each extra
         * signature is offset so they never stack exactly. */
        fun addSignature(bmp: Bitmap?) {
            if (bmp == null) return
            val aspect = bmp.height.toFloat() / bmp.width.toFloat()
            var wPt = signPageW * 0.30f
            var hPt = wPt * aspect
            // v0.1.260 (audit C1, 2026-12-04): a tall signature
            // (aspect > ~4.7 on A4) made hPt > signPageH, so
            // coerceIn(0f, signPageH - hPt) threw
            // IllegalArgumentException (max < min) and crashed on
            // Done. Scale the signature down to fit the page
            // height first (same pattern as the size slider),
            // keeping the aspect ratio.
            if (hPt > signPageH) {
                hPt = signPageH
                wPt = hPt / aspect
            }
            val n = placedSigs.count { it.page == signPageIndex }
            val offPt = (n * 24f).coerceAtMost(signPageW * 0.3f)
            // v0.1.259 (user 2026-12-04 09:45 IST: "Sign Done
            // kotutha adhu Corner ku pothu default aa.. But Center
            // ku varanum apo than move pani veika crt aa iurkuum"):
            // the signature used to land at the bottom-right
            // CORNER (x = right edge, y = 12pt from bottom) —
            // half off-screen and hard to grab. Now it lands at
            // the page CENTRE by default, so the user can drag it
            // where they want. Extra signatures offset diagonally
            // from the centre (clamped on-page).
            val sig = PlacedSig(
                bitmap = bmp, page = signPageIndex,
                pageW = signPageW, pageH = signPageH,
                xPt = ((signPageW - wPt) / 2f + offPt).coerceIn(0f, (signPageW - wPt).coerceAtLeast(0f)),
                yPt = ((signPageH - hPt) / 2f + offPt).coerceIn(0f, (signPageH - hPt).coerceAtLeast(0f)),
                wPt = wPt, hPt = hPt
            )
            placedSigs.add(sig)
            // v0.1.260 (audit M-P11): track the placed bitmap so
            // dismiss recycles it — placed signatures leaked one
            // full bitmap each before. (Recycle happens after the
            // overlay view is removed, and signMultiple already
            // copied the pixels by then.)
            genericOverlayBitmaps.add(bmp)
            selectedSig = sig
            refreshSignOverlays()
            updateSignButton()
        }

        /** v0.1.193: confirm the placed signature(s) — stamp them
         * all to a temp PDF in the cache, then show the PREVIEW /
         * result screen. Only that screen's Save button publishes
         * (no direct save). Used by both Done and the bottom Save. */
        // v0.1.356: double-tap guard — two taps started two
        // signing runs and two result screens.
        var signFinishing = false
        fun finishSigning() {
            if (signFinishing) return
            if (placedSigs.isEmpty()) {
                toast("Tap Sign PDF and draw your signature first")
                return
            }
            if (frameW <= 0) {
                toast("Still loading the page — try again in a second")
                return
            }
            // Stamp EVERY placed signature in one pass (Fix #47).
            // (P-M14): encode COPIES of the placed bitmaps —
            // dismissGenericOverlay recycles the placed bitmaps
            // while this worker may still be encoding them in
            // signMultiple, which then failed with a generic
            // "Sign failed". Copies are recycled in finally.
            val copies = placedSigs.map { sig ->
                try {
                    sig.bitmap.copy(sig.bitmap.config ?: Bitmap.Config.ARGB_8888, false)
                } catch (_: Throwable) {
                    sig.bitmap // copy failed — encode the original
                }
            }
            // (P-M4): snapshot the placed bitmap references alongside
            // the copies. The finally block below used to index the
            // LIVE placedSigs list — removeSig mutates that list on
            // the UI thread, so a mid-stamp ✕ could throw
            // IndexOutOfBoundsException or compare against the WRONG
            // signature and recycle a bitmap still on screen. The
            // snapshot is immutable, so it can never shift under us.
            val snapBitmaps = placedSigs.map { it.bitmap }
            val placements = placedSigs.mapIndexed { idx, sig ->
                PdfTools.SignPlacement(copies[idx], sig.page, sig.xPt, sig.yPt, sig.wPt, sig.hPt)
            }
            val count = placedSigs.size
            signFinishing = true
            val job = startPdfJob()
            Thread {
                try {
                    val out = File(hakunaaCacheDir(), "femilaa_signed_${System.currentTimeMillis()}.pdf")
                    val ok = PdfTools.signMultiple(input, out, placements)
                    safeUi {
                        if (!jobAlive(job) || genericOverlay == null) return@safeUi
                        if (ok) {
                            showPdfResultScreen(
                                "Sign PDF", out, total,
                                "Signed • $count signature${if (count == 1) "" else "s"}"
                            )
                        } else {
                            signFinishing = false
                            toast("Sign failed — check the file and try again")
                        }
                    }
                } catch (_: Throwable) {
                    safeUi {
                        signFinishing = false
                        if (jobAlive(job)) toast("Sign failed — check the file and try again")
                    }
                } finally {
                    // Recycle only real copies — never the placed
                    // bitmap itself (it still belongs to the screen).
                    // Indexed against the SNAPSHOT, never the live
                    // list (P-M4 — see above).
                    for (idx in copies.indices) {
                        if (copies[idx] !== snapBitmaps[idx]) {
                            try { copies[idx].recycle() } catch (_: Throwable) { }
                        }
                    }
                }
            }.start()
        }
        // v0.1.353 (big-PDF lag fix): Sign used to (a) render
        // ALL 390 strip thumbnails up front, adding a view +
        // repainting the whole strip per page on the UI thread
        // (O(n^2)) and keeping every bitmap, and (b) fully
        // re-parse the PDF twice per page turn (pageInfo +
        // render), competing with the strip thread — the
        // preview and next-page felt dead. Now one parsed
        // document (ThumbSession) + one worker queue: current
        // page first (priority), neighbours prefetched, strip
        // thumbs only for visible cells, both caches bounded,
        // stale requests dropped.
        val signSession = registerThumbSession()
        data class SignReq(val page: Int, val main: Boolean)
        val signPageCache = LinkedHashMap<Int, Bitmap>(16, 0.75f, true)
        val signStripCache = LinkedHashMap<Int, Bitmap>(16, 0.75f, true)
        val signVisibleStrip: MutableSet<Int> =
            Collections.synchronizedSet(mutableSetOf<Int>())
        val signLoadingMain = mutableSetOf<Int>()
        val signLoadingStrip = mutableSetOf<Int>()
        var signStripAdapter: RecyclerView.Adapter<*>? = null
        var signLoadGen = 0
        lateinit var signQueue: ThumbQueue<SignReq>
        signQueue = ThumbQueue<SignReq>(
            isWanted = { req ->
                if (req.main) {
                    kotlin.math.abs(req.page - signPageIndex) <= 1
                } else {
                    req.page in signVisibleStrip
                }
            },
            isPriority = { it.main && it.page == signPageIndex },
            render = { req ->
                signSession.render(
                    input, req.page, if (req.main) 720 else 160
                )
            },
            onDrop = { req ->
                safeUi {
                    if (req.main) signLoadingMain.remove(req.page)
                    else signLoadingStrip.remove(req.page)
                }
            },
            deliver = { req, bmp ->
                safeUi {
                    if (req.main) signLoadingMain.remove(req.page)
                    else signLoadingStrip.remove(req.page)
                    if (bmp == null) return@safeUi
                    if (genericOverlay == null || signSession.isClosed()) {
                        try { bmp.recycle() } catch (_: Throwable) { }
                        return@safeUi
                    }
                    if (req.main) {
                        val existing = signPageCache[req.page]
                        if (existing != null) {
                            try { bmp.recycle() } catch (_: Throwable) { }
                        } else {
                            signPageCache[req.page] = bmp
                            genericOverlayBitmaps.add(bmp)
                            while (signPageCache.size > 5) {
                                val eldest = signPageCache.keys
                                    .firstOrNull { it != signPageIndex }
                                    ?: break
                                val old = signPageCache.remove(eldest)
                                if (old != null) {
                                    genericOverlayBitmaps.remove(old)
                                    try { old.recycle() } catch (_: Throwable) { }
                                }
                            }
                        }
                        if (req.page == signPageIndex) {
                            val shown = signPageCache[req.page]
                            if (shown != null) {
                                signPageBitmap = shown
                                pageIv.setImageBitmap(shown)
                                refreshSignOverlays()
                            }
                            // Prefetch neighbours (bounded cache
                            // above) so next/prev is instant.
                            for (near in listOf(req.page - 1, req.page + 1)) {
                                if (near in 0 until total &&
                                    !signPageCache.containsKey(near) &&
                                    signLoadingMain.add(near)
                                ) {
                                    signQueue.enqueue(SignReq(near, true))
                                }
                            }
                        }
                    } else {
                        val existing = signStripCache[req.page]
                        if (existing != null) {
                            try { bmp.recycle() } catch (_: Throwable) { }
                        } else {
                            signStripCache[req.page] = bmp
                            genericOverlayBitmaps.add(bmp)
                            while (signStripCache.size > 48) {
                                val eldest = signStripCache.keys
                                    .firstOrNull { it !in signVisibleStrip }
                                    ?: break
                                val old = signStripCache.remove(eldest)
                                if (old != null) {
                                    genericOverlayBitmaps.remove(old)
                                    try { old.recycle() } catch (_: Throwable) { }
                                }
                            }
                        }
                        signStripAdapter?.notifyItemChanged(req.page)
                    }
                }
            }
        )

        /** Apply a page's geometry once its size is known —
         *  frame size, stage layout, overlays, page render. */
        fun applyPageGeometry(index: Int, info: Triple<Int, Float, Float>) {
            // v0.1.260 (audit M-P7): only move to the new page
            // AFTER it opens — setting signPageIndex first left
            // stale geometry (and the old page image) showing when
            // a page would not open, and a later signature would
            // stamp with the wrong page's dimensions.
            val prevSignPage = signPageIndex
            signPageIndex = index
            if (prevSignPage != index) {
                signStripAdapter?.notifyItemChanged(prevSignPage)
                signStripAdapter?.notifyItemChanged(index)
            }
            // Switching pages selects the first signature on that
            // page (or none) — signatures on other pages stay put.
            selectedSig = placedSigs.firstOrNull { it.page == index }
            signPageW = info.second
            signPageH = info.third
            val screenW = resources.displayMetrics.widthPixels - dp(32)
            var w = screenW
            var h = (w * signPageH / signPageW).toInt()
            val maxH = dp(460)
            if (h > maxH) {
                h = maxH
                w = (h * signPageW / signPageH).toInt()
            }
            frameW = w
            frameH = h
            pageFrame.layoutParams = FrameLayout.LayoutParams(w, h).apply {
                gravity = Gravity.CENTER
            }
            pageFrame.requestLayout()
            refreshSignOverlays()
            // v0.1.353: cached page shows instantly; otherwise
            // queue it (priority) on the single worker — no
            // per-turn full parse, no competing strip thread.
            val cachedPage = signPageCache[index]
            if (cachedPage != null) {
                signPageBitmap = cachedPage
                pageIv.setImageBitmap(cachedPage)
                refreshSignOverlays()
                for (near in listOf(index - 1, index + 1)) {
                    if (near in 0 until total &&
                        !signPageCache.containsKey(near) &&
                        signLoadingMain.add(near)
                    ) {
                        signQueue.enqueue(SignReq(near, true))
                    }
                }
            } else if (signLoadingMain.add(index)) {
                signQueue.enqueue(SignReq(index, true))
            }
        }

        fun loadPage(index: Int) {
            // (P-H2): page 0's size is already known from the
            // caller (signPdf loaded pageInfo at pick time) — no
            // document load on the UI thread at all. Any other
            // page reads its size from the session's already-
            // parsed document on a worker thread (v0.1.353: no
            // fresh full parse per turn), and the geometry is
            // only applied after it opens (M-P7). Rapid taps:
            // only the latest request applies.
            val gen = ++signLoadGen
            if (index == 0 && firstPageW > 0f && firstPageH > 0f) {
                applyPageGeometry(0, Triple(total, firstPageW, firstPageH))
                return
            }
            Thread {
                val info = signSession.pageInfo(input, index)
                    ?: return@Thread
                safeUi {
                    if (genericOverlay == null || gen != signLoadGen) {
                        return@safeUi
                    }
                    applyPageGeometry(index, info)
                }
            }.start()
        }

        // Signature size slider.
        val sizeLabel = TextView(this).apply {
            text = "Signature size"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(sizeLabel)
        // Signature size slider (v0.1.156, Fix #46): maps 0..150 to
        // 10%..90% of the page width, so the signature can actually
        // be made small (the old 22%..90% range bottomed out too
        // big). Resizes the SELECTED signature live, centred, in
        // PDF points — the stamp uses exactly that size.
        val sbSize = SeekBar(this).apply {
            max = 150
            progress = 40
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        seekSize = sbSize
        sbSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (syncingSlider || !fromUser) return
                val sig = selectedSig ?: return
                if (frameW <= 0) return
                val aspect = sig.bitmap.height.toFloat() / sig.bitmap.width.toFloat()
                val centreX = sig.xPt + sig.wPt / 2f
                val centreY = sig.yPt + sig.hPt / 2f
                sig.wPt = (sig.pageW * (0.10f + progress / 150f * 0.80f)).coerceIn(12f, sig.pageW)
                sig.hPt = sig.wPt * aspect
                if (sig.hPt > sig.pageH) {
                    sig.hPt = sig.pageH
                    sig.wPt = sig.hPt / aspect
                }
                sig.xPt = (centreX - sig.wPt / 2f).coerceIn(0f, (sig.pageW - sig.wPt).coerceAtLeast(0f))
                sig.yPt = (centreY - sig.hPt / 2f).coerceIn(0f, (sig.pageH - sig.hPt).coerceAtLeast(0f))
                refreshSignOverlays()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        root.addView(sbSize)

        // Page thumbnail strip (multi-page PDFs).
        // v0.1.353 (big-PDF lag fix): a lazy horizontal
        // RecyclerView with the SAME cell size/look as the old
        // HorizontalScrollView strip — only visible cells
        // exist and only their thumbnails render (bounded
        // cache), instead of 390 views + 390 bitmaps built
        // one-by-one on the UI thread.
        val strip = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(
                this@PdfToolsActivity, LinearLayoutManager.HORIZONTAL, false
            )
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(76)
            ).apply { topMargin = dp(8) }
            isHorizontalScrollBarEnabled = false
        }
        root.addView(strip)
        class SignStripVH(val iv: ImageView) : RecyclerView.ViewHolder(iv) {
            var page: Int = -1
        }
        signStripAdapter = object : RecyclerView.Adapter<SignStripVH>() {
            override fun getItemCount(): Int = total
            override fun onCreateViewHolder(
                parent: ViewGroup, viewType: Int
            ): SignStripVH {
                val iv = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = RecyclerView.LayoutParams(dp(56), dp(72)).apply {
                        marginEnd = dp(8)
                    }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                }
                val holder = SignStripVH(iv)
                iv.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) loadPage(pos)
                }
                return holder
            }
            override fun onBindViewHolder(holder: SignStripVH, position: Int) {
                holder.page = position
                signVisibleStrip.add(position)
                holder.iv.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8f * resources.displayMetrics.density
                    setColor(AppTheme.bg(Color.parseColor("#F1F3F4")))
                    if (position == signPageIndex) {
                        setStroke(dp(2), getColor(R.color.femilaa_blue))
                    }
                }
                val bmp = signStripCache[position]
                if (bmp != null) {
                    holder.iv.setImageBitmap(bmp)
                } else {
                    holder.iv.setImageBitmap(null)
                    if (signLoadingStrip.add(position)) {
                        signQueue.enqueue(SignReq(position, false))
                    }
                }
            }
            override fun onViewRecycled(holder: SignStripVH) {
                if (holder.page >= 0) signVisibleStrip.remove(holder.page)
                holder.page = -1
                super.onViewRecycled(holder)
            }
        }
        strip.adapter = signStripAdapter

        // v0.1.193: Done button — confirms the placed signature(s)
        // and opens the preview/result screen. Hidden until a
        // signature is placed (updateSignButton toggles it), and
        // hidden while the pad is open.
        btnDone = popupPillButton("Done", true) {
            finishSigning()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(12) }
        }
        root.addView(btnDone)

        // Signature pad (iLovePDF style): replaces the stage while
        // drawing. Draw with finger, pick a pen colour, archive the
        // signature for next time, Delete to clear, Done to place.
        val padBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
        }
        val padLabel = TextView(this).apply {
            text = "Draw your signature"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        padBox.addView(padLabel)
        val pad = SignaturePadView(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(Color.WHITE)
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CBD5E1")))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        padBox.addView(pad)
        // v0.1.258 (user-approved redesign mockup v6): the pad
        // controls live in one light-grey card — Stroke pills,
        // Colour dots, divider, then equal Delete / Done buttons.
        val controlsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(AppTheme.bg(Color.parseColor("#F8F9FA")))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        padBox.addView(controlsCard)
        fun sectionLabel(text: String): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text_secondary))
            }
        }
        controlsCard.addView(sectionLabel("Stroke"))
        // Editor tools for the pad (v0.1.156, Fix #48): pen
        // boldness (Thin / Medium / Bold), Eraser, Undo — small
        // pills in one slim row, so the pad stays clean.
        val padTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        fun toolPill(text: String): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                // v0.1.259 FIX (user 2026-12-04 09:41 IST, v0.1.258
                // phone test: "Bottom la Medium Button Broken,
                // Perfect align venum"): "Medium" (6 chars) wrapped
                // to 2 lines in the equal-width pill — 12sp + 12dp
                // side padding was wider than the ~53dp pill. Now
                // 11sp + 2dp side padding + 4dp gaps, so "Medium"
                // fits on ONE line, and maxLines = 1 guarantees it
                // can never wrap again.
                maxLines = 1
                setPadding(dp(2), dp(7), dp(2), dp(7))
                isClickable = true
                isFocusable = true
                // v0.1.258 (redesign v6, user: "length kooota aa
                // kalam.. Space irku la right la empty aa. So
                // perfect a fix. Align perfectly"): EQUAL width —
                // weight 1 each, so the 5 pills fill the whole
                // row with no empty space on the right.
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = dp(4) }
            }
        }
        fun paintToolPill(pill: TextView, active: Boolean, enabled: Boolean = true, tool: Boolean = false) {
            pill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                if (active) setColor(pdfPillFilledColor())
                else if (tool) {
                    // v0.1.258 (redesign v6, user: "Erasor and Undo
                    // Button differ katanum"): tools are NOT width
                    // pills — soft grey fill, no outline, so they
                    // read as a different group.
                    setColor(AppTheme.bg(Color.parseColor("#E5E7EB")))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
            }
            pill.setTextColor(if (active) Color.WHITE else getColor(R.color.femilaa_text))
            pill.alpha = if (enabled) 1f else 0.4f
        }
        lateinit var widthPills: List<TextView>
        lateinit var eraserPill: TextView
        lateinit var undoPill: TextView
        fun paintPadTools() {
            val widths = listOf(4f, 7f, 12f)
            for (i in widthPills.indices) {
                paintToolPill(widthPills[i], !pad.isErasing() && pad.currentWidth() == widths[i])
            }
            paintToolPill(eraserPill, pad.isErasing(), tool = true)
            paintToolPill(undoPill, false, pad.canUndo(), tool = true)
        }
        widthPills = listOf("Thin" to 4f, "Medium" to 7f, "Bold" to 12f).map { (label, w) ->
            toolPill(label).apply {
                setOnClickListener {
                    pad.setStrokeWidth(w)
                    paintPadTools()
                }
                padTools.addView(this)
            }
        }
        eraserPill = toolPill("Eraser").apply {
            setOnClickListener {
                pad.setEraser(!pad.isErasing())
                paintPadTools()
            }
            padTools.addView(this)
        }
        undoPill = toolPill("Undo").apply {
            setOnClickListener {
                if (pad.undo()) paintPadTools()
            }
            padTools.addView(this)
        }
        // v0.1.258: last pill has no trailing margin, so the row
        // ends exactly at the right edge (perfect alignment).
        (undoPill.layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        pad.onStrokeEnd = { paintPadTools() }
        paintPadTools()
        controlsCard.addView(padTools)
        controlsCard.addView(sectionLabel("Colour").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        val padRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val colorDots = mutableListOf<TextView>()
        // v0.1.257 (user 2026-12-03 20:16 IST: "Bottom colors
        // Red and Green, Inu Most used colors add pananum") —
        // 3 -> 7 dots: the most-used pen colours. Dots stay 32dp
        // — the "Archive your signature" checkbox was removed
        // (user 20:20 IST) so all 7 fit on the full row.
        // v0.1.258 (user-approved redesign mockup v6): 8th colour
        // Brown added — 8 dots spread end-to-end (see the dot
        // wrapper below) so the row aligns perfectly.
        val penColors = listOf(
            0xFF111827.toInt(), // Black
            0xFF1E88E5.toInt(), // Blue
            0xFFD32F2F.toInt(), // Red
            0xFF2E7D32.toInt(), // Green
            0xFF9AA0A6.toInt(), // Grey
            0xFF7B1FA2.toInt(), // Purple
            0xFFF57C00.toInt(), // Orange
            0xFF795548.toInt()  // Brown
        )
        fun paintDots() {
            for (i in colorDots.indices) {
                colorDots[i].background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(penColors[i])
                    if (penColors[i] == signSigColor) {
                        setStroke(dp(2), getColor(R.color.femilaa_blue))
                    }
                }
            }
        }
        for (color in penColors) {
            val dot = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                isClickable = true
                isFocusable = true
            }
            dot.setOnClickListener {
                signSigColor = color
                pad.setInkColor(color)
                paintDots()
                paintPadTools()
            }
            colorDots.add(dot)
            // v0.1.258 (redesign v6, user: "Okk colors perfect aa
            // align panitu, Left end ku right ku yetha mari"): each
            // dot sits in an equal-weight slot, so the 8 dots spread
            // evenly from the left end to the right end.
            val slot = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            slot.addView(dot)
            padRow.addView(slot)
        }
        paintDots()
        // v0.1.257 (user 2026-12-03 20:20 IST: "7 colors um epdi
        // space irukatu laa.. So antha Archive sign a remove
        // panita space kidaikum..") — the "Archive your signature"
        // checkbox is REMOVED so the 7 colour dots get the full
        // row. signArchive stays false (nothing sets it now), so
        // nothing is archived; a previously archived signature
        // can still be reused via "Use saved signature".
        controlsCard.addView(padRow)
        // v0.1.258 (redesign v6): divider above the bottom actions.
        controlsCard.addView(View(this).apply {
            setBackgroundColor(AppTheme.bg(Color.parseColor("#E2E8F0")))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(14) }
        })
        val padBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        // v0.1.258 (redesign v6, user: "bottom la Button perfect
        // a irukanum"): Delete is a real red-outline button now
        // (was plain red text), EQUAL width with Done.
        val tvPadDelete = TextView(this).apply {
            text = "Delete"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(2), AppTheme.border(Color.parseColor("#D32F2F")))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(6)
            }
            isClickable = true
            isFocusable = true
        }
        tvPadDelete.setOnClickListener { pad.clear(); paintPadTools() }
        padBottom.addView(tvPadDelete)
        val btnPadDone = popupPillButton("Done", true) {
            if (pad.isEmpty()) {
                toast("Draw your signature first")
                return@popupPillButton
            }
            val bmp = pad.toBitmap()
            if (bmp == null) {
                toast("Draw your signature first")
                return@popupPillButton
            }
            if (signArchive) {
                Thread {
                    try {
                        val archive = File(filesDir, "archived_signature.png")
                        FileOutputStream(archive).use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    } catch (_: Throwable) { }
                }.start()
            }
            padBox.visibility = View.GONE
            stageOuter.visibility = View.VISIBLE
            sizeLabel.visibility = View.VISIBLE
            seekSize?.visibility = View.VISIBLE
            strip.visibility = View.VISIBLE
            signBottomRow?.visibility = View.VISIBLE
            btnSign?.visibility = View.VISIBLE
            signFileLine.visibility = View.VISIBLE
            addSignature(bmp)
        }.apply {
            // v0.1.258 (redesign v6): EQUAL width with Delete.
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(6)
            }
        }
        padBottom.addView(btnPadDone)
        controlsCard.addView(padBottom)
        root.addView(padBox)

        // Bottom row (v0.1.193): Back (left) + Save (right).
        // "Sign PDF" now sits right below the preview page.
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        signBottomRow = bottomRow
        val btnBack = popupPillButton("Back", false) { attemptLeavePdf { dismissGenericOverlay() } }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnSave = popupPillButton("Save", true) {
            finishSigning()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        bottomRow.addView(btnBack)
        bottomRow.addView(btnSave)
        root.addView(bottomRow)
        // "Sign PDF" button — right BELOW the preview page
        // (v0.1.256, user 2026-12-03 19:31 IST: "Antha Sign PDF
        // button preview ku keela varanum"). It was inserted at
        // root index 2, which put it ABOVE the preview — the old
        // comment ("file line=0, stage=1") forgot the header is
        // child 0, so stage is child 2, not 1. Now inserted
        // directly after the preview stage, before "Signature size".
        btnSign = popupPillButton("Add Sign", false) {
            // v0.1.256 (user 2026-12-03 19:34 IST: "Oru sign add
            // panitu.. Mela Add kotutha New Open aagama old sign
            // draw la apdiyae iruku fresh a irukanum laa... And
            // draw place la edhuku Add Button mela") — two fixes:
            // (1) FRESH pad: clear the old drawing, so adding
            // another signature starts on an empty canvas (the
            // old signature stayed on the pad). (2) Hide the Add
            // button itself while drawing — it sat on top of the
            // draw place for no reason. The pad Done handler
            // already sets it back to VISIBLE.
            // v0.1.259 (user 2026-12-04 09:44 IST: "Default aa..
            // Medium la than irukanum.. Back poitu vantha.. Eraser
            // laye iruka kootathu, Epo ulla vanthalu Medium than
            // irukanum"): ALWAYS reset to Medium (7f) on pad open
            // — setStrokeWidth clears Eraser too, so the pad can
            // never reopen stuck on Eraser.
            pad.clear()
            pad.setStrokeWidth(7f)
            paintPadTools()
            btnSign?.visibility = View.GONE
            stageOuter.visibility = View.GONE
            sizeLabel.visibility = View.GONE
            seekSize?.visibility = View.GONE
            strip.visibility = View.GONE
            btnDone?.visibility = View.GONE
            bottomRow.visibility = View.GONE
            signFileLine.visibility = View.GONE
            padBox.visibility = View.VISIBLE
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(12) }
        }
        root.addView(btnSign, root.indexOfChild(stageOuter) + 1)
        updateSignButton()

        // Saved signature from an earlier session (archive).
        val archived = File(filesDir, "archived_signature.png")
        if (archived.exists()) {
            val tvSaved = TextView(this).apply {
                text = "Use saved signature"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_blue))
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            tvSaved.setOnClickListener {
                Thread {
                    try {
                        val bmp = android.graphics.BitmapFactory.decodeFile(archived.absolutePath)
                        safeUi {
                            if (bmp != null) addSignature(bmp)
                            else toast("Saved signature could not be read")
                        }
                    } catch (_: Throwable) {
                        safeUi { toast("Saved signature could not be read") }
                    }
                }.start()
            }
            root.addView(tvSaved)
        }

        // v0.1.258 (user 2026-12-03 21:02 IST: "Mela X press pana
        // tool vitu exit ilaa.. Just back ponum." + 21:03 IST:
        // "Intha screen vitu back pona.. Tool close ila Previous
        // screen than varanum."): when the draw pad is open, X /
        // system Back go BACK to the preview — they must NOT exit
        // the tool. This closes the pad and restores the preview
        // (same restore as the pad Done handler, but WITHOUT
        // placing a signature), and returns true when it did.
        // When the pad is closed it returns false, so X / Back
        // fall through to the normal leave-the-tool behaviour.
        fun closeSignPad(): Boolean {
            if (padBox.visibility != View.VISIBLE) return false
            padBox.visibility = View.GONE
            stageOuter.visibility = View.VISIBLE
            sizeLabel.visibility = View.VISIBLE
            seekSize?.visibility = View.VISIBLE
            strip.visibility = View.VISIBLE
            signBottomRow?.visibility = View.VISIBLE
            btnSign?.visibility = View.VISIBLE
            signFileLine.visibility = View.VISIBLE
            updateSignButton()
            return true
        }
        signPadBackAction = ::closeSignPad
        // X (top-left, header child 0) — override the
        // newToolOverlay default (which always leaves the tool).
        val signHeader = root.getChildAt(0) as LinearLayout
        (signHeader.getChildAt(0) as TextView).setOnClickListener {
            if (!closeSignPad()) {
                attemptLeavePdf { dismissGenericOverlay() }
            }
        }

        loadPage(0)
    }







}
