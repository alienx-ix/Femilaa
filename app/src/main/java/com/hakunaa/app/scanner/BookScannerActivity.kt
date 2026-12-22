package com.hakunaa.app.scanner

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.femilaa.app.R
import com.hakunaa.app.core.FileUtils
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.hakunaa.app.core.StatusBar

/**
 * Book Scan — scan a whole book, two pages at a time.
 *
 * The phone is held in LANDSCAPE so both pages of an open book
 * fit side by side. A dashed spine line splits them into A
 * (left page, 1st) and B (right page, 2nd); the line is MANUAL
 * only (v0.1.71) — the user drags it to the fold, it never
 * moves on its own, and it stays put between spreads.
 *
 * - Double (default): one capture takes BOTH pages at once —
 *   A first, then B — each saved RAW (v0.1.77) and filtered
 *   exactly once in Enhance. Flip the book, capture again,
 *   and the pages keep appending in order.
 * - Single: tap the page to scan (A or B), then capture takes
 *   only that page.
 *
 * Capture is MANUAL (a book's pages change while you flip, so
 * auto-capture would fire at the wrong moment). After every
 * capture a thumbnail of the page flies from the centre to the
 * Pages button (v0.1.73) and the count ticks up when it lands,
 * like a professional scanner. When the user is done — Pages or
 * Save PDF — the book goes through the Filter (Enhance) screen
 * first, like a Batch (v0.1.71): pick a filter per page (or one
 * for all), crop or adjust a page, then the Preview (Pages)
 * screen to reorder, rotate or delete, then Export. Review and
 * reorder on the Pages screen; save the whole book as one PDF.
 *
 * A 2D Spirit Level (v0.1.102) sits right next to the Capture
 * button, exactly like Single/Batch — display-only, always on.
 *
 * The camera permission is asked the same way as the main
 * scanner (it is normally already granted by then).
 *
 * No cloud, no account. Files never leave the phone.
 */
class BookScannerActivity : AppCompatActivity() {

    private val pages = mutableListOf<File>()
    private var leaveDialog: Dialog? = null
    // Raw file for each page (v0.1.77), as in ScannerActivity:
    // the cropped file a page came from, keyed by the page's
    // CURRENT file path. Enhance must filter from the raw
    // file, never from an already-filtered file, or the
    // filter stacks and the image comes out overexposed.
    private val rawPaths = mutableMapOf<String, String>()

    /** The raw (unfiltered) file for a page. */
    private fun rawPathFor(page: File): String =
        rawPaths[page.absolutePath] ?: page.absolutePath

    /** Apply Enhance's result (v0.1.77): for each returned
     *  (source, enhanced) pair, find the page whose raw file
     *  is that source and replace it with the enhanced file,
     *  remembering the raw file for next time.
     *
     *  A re-cropped page's new file matches NO source path
     *  (H16): fall back to matching BY POSITION — the
     *  returned lists run in the same page order Enhance
     *  received, so index i is page i — but only when the
     *  counts line up; if Enhance skipped a page, positions
     *  shift and a positional match would put a page in the
     *  wrong slot. Placements are computed first and applied
     *  only when every entry placed: if any entry cannot be
     *  placed, return false (no partial swaps) so the
     *  caller's single-path fallback runs. */
    private fun applyEnhancedPages(
        enhanced: ArrayList<String>?,
        sources: ArrayList<String>?
    ): Boolean {
        if (enhanced == null || sources == null) return false
        if (enhanced.isEmpty()) return false
        if (sources.size < enhanced.size) return false
        // Compute every placement before mutating anything.
        val placements = mutableListOf<Triple<Int, File, String>>()
        val claimed = mutableSetOf<Int>()
        for (i in enhanced.indices) {
            val src = sources.getOrNull(i) ?: return false
            val newFile = File(enhanced[i])
            if (!newFile.exists()) return false
            var idx = pages.indexOfFirst { rawPathFor(it) == src }
            if (idx < 0 && enhanced.size == pages.size && i < pages.size) {
                // Re-cropped page: no source path matches, so
                // place it by position (same index).
                idx = i
            }
            if (idx < 0 || idx in claimed) return false
            claimed.add(idx)
            placements.add(Triple(idx, newFile, src))
        }
        for ((idx, newFile, src) in placements) {
            val old = pages[idx]
            rawPaths.remove(old.absolutePath)
            pages[idx] = newFile
            rawPaths[newFile.absolutePath] = src
        }
        return true
    }

    private var docName: String? = null
    // The bitmap shown in the small persistent thumbnail
    // beside the Pages count (v0.1.74) — kept so it can be
    // recycled when a newer capture replaces it.
    private var lastPageThumbBmp: Bitmap? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null

    // Camera lifecycle (the black-screen fix). The camera is
    // bound while this screen is visible and released the
    // moment it leaves; a fresh bind on every resume guarantees
    // the preview comes back after returning from another
    // screen (Book Scan, Pages, Enhance, Export). cameraBound
    // means a bind succeeded; cameraStarting means a bind is
    // in flight (onResume calls startCamera too, so the two
    // must not double-bind).
    private var cameraProvider: androidx.camera.lifecycle.ProcessCameraProvider? = null
    private var cameraResumed = false
    private var cameraBound = false
    private var cameraStarting = false
    private var torchOn = false
    private var isCapturing = false
    // S-M10: true while an Enhance launch is in flight —
    // a double-tap on Pages / Save PDF used to open Enhance
    // twice. Cleared when the Enhance result returns.
    private var enhanceInFlight = false
    private var doubleMode = true
    private var selectedSide = SpineLineView.SIDE_LEFT
    private var spineFraction = 0.5f

    // Spirit Level (v0.1.102): the 2D bullseye next to the
    // Capture button, exactly like Single/Batch. Display-only,
    // always on — it shows the phone's tilt live so the user
    // holds the book level. Same sensor pattern as the main
    // scanner, but no Settings toggle here.
    private var sensorManager: SensorManager? = null
    private var levelSensor: Sensor? = null
    private var smoothRoll = 0f
    private var smoothPitch = 0f
    private val levelListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            val roll = SpiritLevelView.rollFromAccelerometer(x, y, z)
            val pitch = SpiritLevelView.pitchFromAccelerometer(x, y, z)
            // Low-pass: the bubble must not jitter with every
            // hand tremor.
            smoothRoll += 0.25f * (roll - smoothRoll)
            smoothPitch += 0.25f * (pitch - smoothPitch)
            findViewById<SpiritLevelView>(R.id.levelView)
                .setTilt(smoothRoll, smoothPitch)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun spineLine(): SpineLineView =
        findViewById(R.id.spineLine)

    /** Hide the status bar (v0.1.108): Book is a full-screen
     *  camera and the user does not want the clock / battery
     *  strip on it. A swipe from the top reveals it briefly
     *  (transient), then it hides again. Called in onCreate
     *  and onResume so it stays hidden on every return. */
    private fun hideStatusBar() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.statusBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this@BookScannerActivity, "Camera permission is needed to scan. Allow it in Settings.", Toast.LENGTH_LONG).show()
            }
        }

    // Book → Filter (Enhance) first (v0.1.71): the Book flow
    // was capture → Pages/Export with no Filter screen, so a
    // book page could never change its filter or be cropped /
    // adjusted. Now Pages and Save PDF both open Enhance for
    // the first page with "Apply to all pages" already ticked
    // (one filter covers the book; the user can swipe pages
    // and pick a filter per page, or un-tick it). Back from
    // Enhance cancels — the pages stay on the camera. On save,
    // the first page is replaced by the enhanced file and the
    // PREVIEW screen (Pages) opens: reorder (long-press drag),
    // rotate, delete, full-screen preview, then Save → Export.
    private val enhanceLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            // S-M10: the Enhance launch has returned.
            enhanceInFlight = false
            if (result.resultCode == RESULT_OK) {
                // Enhance returns a new file per page, matched
                // to its raw source (v0.1.77) — each page is
                // replaced in its own slot. Fall back to the
                // old single path.
                val enhanced =
                    result.data?.getStringArrayListExtra(EnhanceActivity.EXTRA_ENHANCED_PATHS)
                val sources =
                    result.data?.getStringArrayListExtra(EnhanceActivity.EXTRA_ENHANCED_SOURCE_PATHS)
                // S-H3: an empty list — or a result nothing
                // could be placed from — is a failure, not a
                // success. Proceeding would open Pages with
                // the raw pages and no error.
                var placed = false
                // H-5: count the pages actually replaced, so
                // a partial Enhance can be reported (below) —
                // applyEnhancedPages returns true for a subset
                // too, and Enhance skips failed pages silently.
                val beforeEnhance = pages.toList()
                if (!enhanced.isNullOrEmpty()) {
                    placed = applyEnhancedPages(enhanced, sources)
                    if (!placed && pages.size == 1) {
                        // Single page: the one enhanced file
                        // can only belong to the one page.
                        val enhancedPath =
                            result.data?.getStringExtra(EnhanceActivity.EXTRA_ENHANCED_PATH)
                        if (enhancedPath != null) {
                            val file = File(enhancedPath)
                            if (file.exists()) {
                                val old = pages[0]
                                val oldRaw = rawPathFor(old)
                                rawPaths.remove(old.absolutePath)
                                pages[0] = file
                                rawPaths[file.absolutePath] = oldRaw
                                placed = true
                            }
                        }
                    }
                }
                if (!placed) {
                    Toast.makeText(
                        this, "Enhance didn't return a page — nothing saved",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@registerForActivityResult
                }
                // H-5: a partial Enhance used to proceed to
                // Pages silently, with a mix of enhanced and
                // raw pages. Say how many pages kept the
                // original, like Pages does (S-M8) — and
                // still proceed. Full success shows no toast.
                val replacedCount = pages.indices.count {
                    pages[it] != beforeEnhance.getOrNull(it)
                }
                if (replacedCount < pages.size) {
                    val kept = pages.size - replacedCount
                    Toast.makeText(
                        this,
                        "Enhanced $replacedCount of ${pages.size} pages — $kept page(s) kept the original",
                        Toast.LENGTH_LONG
                    ).show()
                }
                docName = result.data?.getStringExtra("doc_name") ?: docName
                saveBookDraft()
                openPagesAfterEnhance()
            }
        }

    private val pagesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                // PDF saved from the Pages screen — clear and stay on camera.
                pages.clear()
                rawPaths.clear()
                OverlayStore.clear()
                docName = null
                updateLabels()
                // v0.1.272: the Saved popup on the export screen
                // is the one confirmation — no toast here too.
            } else if (result.resultCode == PdfExportActivity.RESULT_DISCARD) {
                // Discard confirmed on the export screen reached
                // via the Preview (v0.1.71): drop every page so
                // the camera comes back fresh.
                deleteBookPageFiles()
                pages.clear()
                rawPaths.clear()
                OverlayStore.clear()
                docName = null
                updateLabels()
                Toast.makeText(this, "Discarded", Toast.LENGTH_SHORT).show()
            }
            // RESULT_ADD_PAGE or back: stay on the camera, pages kept.
            // But Pages may have deleted or reordered pages —
            // sync to the list it returns (v0.1.90), so a
            // deleted page does not come back the next time
            // the pages are opened.
            val returned = result.data?.getStringArrayListExtra(PagesActivity.EXTRA_PAGE_PATHS)
            if (returned != null) {
                syncPages(returned)
            }
            if (pages.isEmpty()) clearBookDraft() else saveBookDraft()
        }

    /** Replace the batch with the page list Pages returns
     *  (after a delete / reorder there). Pages that are gone
     *  drop out of [rawPaths] and the overlay store too, so
     *  nothing deleted can come back. */
    private fun syncPages(returned: ArrayList<String>) {
        val kept = returned.mapNotNull { path ->
            val f = File(path)
            if (f.exists()) f else null
        }
        val keptSet = kept.map { it.absolutePath }.toSet()
        val removed = pages.filter { it.absolutePath !in keptSet }
        for (file in removed) {
            val raw = rawPathFor(file)
            rawPaths.remove(file.absolutePath)
            OverlayStore.remove(raw)
            // Also drop the raw file itself (if it is a
            // different file), so nothing deleted lingers.
            if (raw != file.absolutePath) {
                try { File(raw).delete() } catch (_: Throwable) { }
            }
        }
        rawPaths.keys.retainAll(keptSet)
        pages.clear()
        pages.addAll(kept)
        updateLabels()
        saveBookDraft()
    }

    /** "Discard this book?" warning (v0.1.92, same as the
     *  Batch leave warning): with pages scanned, leaving
     *  asks first — the pages are NOT saved as a draft, they
     *  are discarded. Cancel keeps scanning. */
    private fun attemptLeave() {
        if (pages.isNotEmpty()) {
            showLeaveBookDialog()
        } else {
            finish()
        }
    }

    private fun showLeaveBookDialog() {
        if (leaveDialog?.isShowing == true) return
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_discard)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        // Width from the SHORTER side (v0.1.104): in landscape
        // widthPixels is the LONG side (2048), so 85% of it
        // made the dialog nearly full-screen. Single/Batch
        // (portrait) use 85% of the short side — the same
        // compact professional dialog. Use the smaller
        // dimension here so Book matches Single exactly.
        val shorter = minOf(
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels
        )
        val width = (shorter * 0.85).toInt()
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        val n = pages.size
        dialog.findViewById<TextView>(R.id.tvDiscardTitle).text = "Discard book?"
        dialog.findViewById<TextView>(R.id.tvDiscardMessage).text =
            if (n == 1) "You have 1 scanned page in this book. Leave now and discard it?"
            else "You have $n scanned pages in this book. Leave now and discard them?"
        dialog.findViewById<View>(R.id.btnDiscardCancel).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<View>(R.id.btnDiscardConfirm).setOnClickListener {
            dialog.dismiss()
            // LOW: confirmed leave — delete the book's page
            // files and drop the overlays, so nothing
            // orphaned is left behind.
            deleteBookPageFiles()
            OverlayStore.clear()
            clearBookDraft()
            finish()
        }
        dialog.setCancelable(true)
        dialog.setOnDismissListener { leaveDialog = null }
        leaveDialog = dialog
        dialog.show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_book_scanner)
        // v0.1.364 (M6): restore persisted overlays with
        // the draft after process death.
        OverlayStore.attach(filesDir)

        // Back (L-S4): OnBackPressedDispatcher, not the
        // deprecated onBackPressed() override — same
        // behaviour (leave warning when pages exist).
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                attemptLeave()
            }
        })

        // Status bar (v0.1.108): HIDDEN in Book — the user
        // does not want the clock / battery strip on the
        // camera screen. The preview already runs truly
        // edge-to-edge (v0.1.102, no inset padding), so
        // hiding the bar just frees the top strip; the
        // buttons keep their explicit margins in the layout.
        // A swipe from the top reveals it briefly.
        StatusBar.setup(this, false, applyInsets = false)
        hideStatusBar()
        // 2026-12-07: the preview stays edge-to-edge, but the
        // two control strips take the REAL navigation-bar
        // inset on their outer side + bottom — in landscape a
        // tall 3-button bar can sit on the side (covering the
        // right strip's Exit / Capture column) or the bottom
        // (covering Pages / Save PDF / Exit). See StatusBar.
        StatusBar.applyNavigationBarPadding(
            findViewById(R.id.bookLeftStrip),
            includeLeft = true, includeRight = false
        )
        StatusBar.applyNavigationBarPadding(
            findViewById(R.id.bookRightStrip),
            includeLeft = false, includeRight = true
        )
        docName = "Femilaa Book " + SimpleDateFormat("dd-MM-yyyy HH.mm", Locale.US).format(Date())

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { attemptLeave() }
        findViewById<ImageButton>(R.id.btnTorch).setOnClickListener { toggleTorch() }
        findViewById<ImageButton>(R.id.btnCapture).setOnClickListener { captureBook() }
        // Exit (v0.1.104, Book only) — right by the Capture
        // button, so leaving does not mean hunting for the
        // corner arrow. Same leave warning as Back.
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnExit)
            .setOnClickListener { attemptLeave() }
        findViewById<TextView>(R.id.tvSingle).setOnClickListener { setDoubleMode(false) }
        findViewById<TextView>(R.id.tvDouble).setOnClickListener { setDoubleMode(true) }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPages)
            .setOnClickListener { openPages() }
        // Thumbnail (v0.1.104) — shows the LAST capture
        // full-screen, so the user can check the page they
        // just scanned without leaving the camera.
        findViewById<ImageView>(R.id.ivLastPageThumb)
            .setOnClickListener { openLastCapture() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSavePdf)
            .setOnClickListener { saveAsPdf() }

        // Spine line: MANUAL only (v0.1.71) — a drag moves it,
        // and it never moves on its own; there is no automatic
        // spine follow. A tap picks a side in Single mode.
        // Double mode takes both pages, so no selection.
        spineLine().onSpineChanged = { fraction ->
            spineFraction = fraction
            // S-M3: the spine is part of the draft now.
            saveBookDraft()
        }
        spineLine().onSideTapped = { side ->
            if (!doubleMode) {
                selectedSide = side
                spineLine().selectedSide = side
            }
        }
        // The spine line lives inside the camera image (the
        // fitCenter bars on the sides are not part of the book).
        // Recompute it on EVERY layout change (v0.1.102) — the
        // old one-shot post{} went stale when the preview was
        // re-laid out (camera bind, inset change), so the spine
        // drifted off the real fold and drags/splits landed in
        // the wrong place.
        val previewView = findViewById<PreviewView>(R.id.previewView)
        previewView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            spineLine().contentRect = previewContentRect()
        }
        previewView.post {
            spineLine().contentRect = previewContentRect()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
        updateLabels()
        restoreBookState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            "page_paths", ArrayList(pages.map { it.absolutePath })
        )
        outState.putStringArrayList(
            "raw_paths", ArrayList(pages.map { rawPathFor(it) })
        )
        outState.putString("doc_name", docName)
        outState.putFloat("spine_fraction", spineFraction)
        outState.putBoolean("double_mode", doubleMode)
        outState.putInt("selected_side", selectedSide)
        outState.putBoolean("torch_on", torchOn)
    }

    /** Restore after rotation / background kill (M-S8):
     *  the system-saved bundle first (same fields Scanner
     *  saves, plus Book's spine/mode/side/torch); the draft
     *  file only on a fresh launch with no bundle. */
    private fun restoreBookState(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList("page_paths")?.let { paths ->
                pages.clear()
                pages.addAll(paths.map { File(it) }.filter { it.exists() })
                savedInstanceState.getStringArrayList("raw_paths")?.let { raws ->
                    for (i in pages.indices) {
                        val raw = raws.getOrNull(i) ?: continue
                        rawPaths[pages[i].absolutePath] = raw
                    }
                }
            }
            savedInstanceState.getString("doc_name")?.let { docName = it }
            spineFraction = savedInstanceState.getFloat("spine_fraction", 0.5f)
            doubleMode = savedInstanceState.getBoolean("double_mode", true)
            selectedSide = savedInstanceState.getInt("selected_side", SpineLineView.SIDE_LEFT)
            torchOn = savedInstanceState.getBoolean("torch_on", false)
            spineLine().setSpineFraction(spineFraction)
            setDoubleMode(doubleMode)
            findViewById<ImageButton>(R.id.btnTorch).setImageResource(
                if (torchOn) R.drawable.ic_bolt_on else R.drawable.ic_bolt
            )
            updateLabels()
            return
        }
        loadBookDraft()
    }

    /** Book draft (M-S8): the page list lives in a small
     *  text file in filesDir (not cache — the OS may evict
     *  cache), rewritten on every change to the book and
     *  cleared on save / discard / confirmed leave. The
     *  pages themselves are already files; only their paths
     *  are stored, so this costs nothing and cannot lose
     *  image data — a missing file is simply skipped on
     *  restore. Only a fallback: the bundle above covers
     *  rotation and a normal background kill.
     *
     *  Format: line 0 = document name, "#..." lines for the
     *  spine / mode / side / torch (S-M3 — these used to
     *  live only in the bundle, so a draft restore reset
     *  the spine to 0.5, the mode to Double and the side to
     *  Left), then one "page|raw" line per page. */
    private fun draftFile(): File = File(filesDir, "book_draft.txt")

    private fun saveBookDraft() {
        try {
            val sb = StringBuilder()
            sb.append(docName ?: "").append('\n')
            sb.append("#spine=").append(spineFraction).append('\n')
            sb.append("#mode=").append(if (doubleMode) "double" else "single").append('\n')
            sb.append("#side=").append(selectedSide).append('\n')
            sb.append("#torch=").append(torchOn).append('\n')
            for (page in pages) {
                sb.append(page.absolutePath).append('|')
                    .append(rawPathFor(page)).append('\n')
            }
            // v0.1.358 (M14): atomic draft write — a kill
            // mid-writeText corrupted the whole draft.
            val target = draftFile()
            val tmp = File(target.parentFile, target.name + ".tmp")
            java.io.FileOutputStream(tmp).use { out ->
                out.write(sb.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                try { out.fd.sync() } catch (_: Throwable) { }
            }
            if (!tmp.renameTo(target)) {
                target.writeText(sb.toString())
                try { tmp.delete() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
        }
    }

    private fun clearBookDraft() {
        try { draftFile().delete() } catch (_: Throwable) { }
        try {
            File(filesDir, "book_draft.txt.tmp").delete()
        } catch (_: Throwable) { }
        try {
            File(filesDir, "pages_order.txt").delete()
        } catch (_: Throwable) { }
    }

    /** One parsed book draft (H-3): the name, the spine /
     *  mode / side / torch settings, and the pages that
     *  still exist on disk. */
    private data class ParsedBookDraft(
        val name: String,
        val spine: Float?,
        val double: Boolean?,
        val side: Int?,
        val torch: Boolean?,
        val pages: List<File>,
        val raws: Map<String, String>
    )

    /** A book-draft header line (H-3): only the headers the
     *  writer ever emits. */
    private fun isBookDraftHeader(line: String) =
        line.startsWith("#spine=") || line.startsWith("#mode=") ||
            line.startsWith("#side=") || line.startsWith("#torch=")

    /** Parse the draft file BY POSITION (H-3): line 0 is
     *  the document name even when it is EMPTY, then the
     *  "#..." header lines, then one "page|raw" line per
     *  page. The old loader filtered out empty lines, so
     *  an empty line 0 vanished and the first header became
     *  the name. A file written by the OLD version has a
     *  header as its line 0 already — the header check
     *  below treats that as a nameless draft and parses
     *  the headers from line 0, so an upgrade mid-draft
     *  still loads correctly. */
    private fun parseBookDraft(): ParsedBookDraft? {
        try {
            val file = draftFile()
            if (!file.exists()) return null
            val lines = file.readLines()
            if (lines.isEmpty()) return null
            var start = 0
            var name = ""
            if (!isBookDraftHeader(lines[0])) {
                name = lines[0]
                start = 1
            }
            var draftSpine: Float? = null
            var draftDouble: Boolean? = null
            var draftSide: Int? = null
            var draftTorch: Boolean? = null
            val restored = mutableListOf<File>()
            val raws = mutableMapOf<String, String>()
            for (line in lines.drop(start)) {
                when {
                    line.startsWith("#spine=") ->
                        draftSpine = line.substring(7).toFloatOrNull()
                    line.startsWith("#mode=") ->
                        draftDouble = line.substring(6) == "double"
                    line.startsWith("#side=") ->
                        draftSide = line.substring(6).toIntOrNull()
                    line.startsWith("#torch=") ->
                        draftTorch = line.substring(7).toBooleanStrictOrNull()
                    else -> {
                        val sep = line.lastIndexOf('|')
                        if (sep < 0) continue
                        val page = File(line.substring(0, sep))
                        if (!page.exists()) continue
                        restored.add(page)
                        raws[page.absolutePath] = line.substring(sep + 1)
                    }
                }
            }
            return ParsedBookDraft(
                name, draftSpine, draftDouble, draftSide,
                draftTorch, restored, raws
            )
        } catch (_: Throwable) {
            return null
        }
    }

    private fun loadBookDraft() {
        val draft = parseBookDraft() ?: return
        // S-M5: the header settings apply even when no pages
        // restore — a spine / mode set before the first
        // capture must survive a background kill.
        if (draft.name.isNotEmpty()) docName = draft.name
        draft.spine?.let { spineFraction = it }
        draft.double?.let { doubleMode = it }
        draft.side?.let { selectedSide = it }
        draft.torch?.let { torchOn = it }
        if (draft.pages.isNotEmpty()) {
            pages.clear()
            pages.addAll(draft.pages)
            rawPaths.clear()
            rawPaths.putAll(draft.raws)
            applyPersistedPageOrder()
        }
        // Apply the restored settings to the UI, like
        // restoreBookState does for the bundle. This runs
        // AFTER the pages are in place: setDoubleMode saves
        // the draft, so it must see the restored pages, not
        // an empty list that would wipe them from the file.
        spineLine().setSpineFraction(spineFraction)
        setDoubleMode(doubleMode)
        findViewById<ImageButton>(R.id.btnTorch).setImageResource(
            if (torchOn) R.drawable.ic_bolt_on else R.drawable.ic_bolt
        )
        updateLabels()
    }


    /** v0.1.358 (M14): apply Pages reorder record if the
     *  page set matches exactly; always consume the record. */
    private fun applyPersistedPageOrder() {
        try {
            val orderFile = File(filesDir, "pages_order.txt")
            if (!orderFile.exists()) return
            val ordered = orderFile.readLines()
                .map { it.trim() }.filter { it.isNotEmpty() }
            try { orderFile.delete() } catch (_: Throwable) { }
            val current = pages.map { it.absolutePath }
            if (ordered.size != current.size) return
            if (ordered.toSet() != current.toSet()) return
            val byPath = pages.associateBy { it.absolutePath }
            val reordered = ordered.mapNotNull { byPath[it] }
            if (reordered.size != pages.size) return
            pages.clear()
            pages.addAll(reordered)
        } catch (_: Throwable) {
        }
    }

    /** Delete every page + raw file of the current book
     *  (confirmed discard / leave only — LOW). Call BEFORE
     *  clearing the lists. */
    private fun deleteBookPageFiles() {
        val files = (pages.map { it.absolutePath } +
            rawPaths.values).distinct().map { File(it) }
        for (file in files) {
            try { file.delete() } catch (_: Throwable) { }
        }
    }

    override fun onResume() {
        super.onResume()
        cameraResumed = true
        // Keep the status bar hidden on every return (v0.1.108)
        // — coming back from Enhance / Pages must not bring
        // the clock strip back onto the camera.
        hideStatusBar()
        // Returning from another screen left the preview BLACK
        // — the Preview use case never re-attached to the
        // recreated surface. Rebind fresh on every resume so
        // the camera always comes back.
        if (!cameraBound) startCamera()
        startSpiritLevel()
    }

    override fun onPause() {
        super.onPause()
        // Release the camera the moment this screen leaves, so
        // the next screen (or the next resume) starts clean —
        // and so no analysis keeps burning CPU in the
        // background while the user is on another screen.
        cameraResumed = false
        cameraBound = false
        cameraStarting = false
        stopSpiritLevel()
        // S-M12: turn the torch off explicitly, like Scanner
        // does — unbinding the camera should extinguish it,
        // but never rely on that alone.
        try {
            camera?.cameraControl?.enableTorch(false)
        } catch (_: Throwable) {
        }
        try {
            cameraProvider?.unbindAll()
        } catch (_: Throwable) {
        }
    }

    /** S-M12: Book had no onDestroy at all — mirror
     *  Scanner's, so the torch is never left on after the
     *  screen is gone. */
    override fun onDestroy() {
        super.onDestroy()
        try {
            camera?.cameraControl?.enableTorch(false)
        } catch (_: Throwable) {
        }
    }

    /** The spirit level only listens while this screen is
     *  visible — a sensor listener left running in the
     *  background would burn battery. */
    private fun startSpiritLevel() {
        if (sensorManager == null) {
            sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager
            levelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }
        val sensor = levelSensor ?: return
        try {
            sensorManager?.registerListener(
                levelListener, sensor, SensorManager.SENSOR_DELAY_UI
            )
        } catch (_: Throwable) {
        }
    }

    private fun stopSpiritLevel() {
        try {
            sensorManager?.unregisterListener(levelListener)
        } catch (_: Throwable) {
        }
    }

    private fun setDoubleMode(double: Boolean) {
        doubleMode = double
        // S-M3: the mode is part of the draft now — persist
        // the switch (onCreate's restore calls this before
        // any page exists, so the empty case still writes a
        // harmless header-only draft).
        saveBookDraft()
        // (The locals are named *_view: a local called "double"
        // would shadow the parameter and break the if below.)
        val singleView = findViewById<TextView>(R.id.tvSingle)
        val doubleView = findViewById<TextView>(R.id.tvDouble)
        if (double) {
            doubleView.background = getDrawable(R.drawable.mode_single_double_selected)
            doubleView.setTextColor(getColor(android.R.color.white))
            doubleView.setTypeface(null, android.graphics.Typeface.BOLD)
            singleView.background = null
            singleView.setTextColor(getColor(android.R.color.white))
            singleView.setTypeface(null, android.graphics.Typeface.NORMAL)
            spineLine().selectedSide = SpineLineView.SIDE_NONE
        } else {
            singleView.background = getDrawable(R.drawable.mode_single_double_selected)
            singleView.setTextColor(getColor(android.R.color.white))
            singleView.setTypeface(null, android.graphics.Typeface.BOLD)
            doubleView.background = null
            doubleView.setTextColor(getColor(android.R.color.white))
            doubleView.setTypeface(null, android.graphics.Typeface.NORMAL)
            spineLine().selectedSide = selectedSide
        }
    }

    private fun toggleTorch() {
        torchOn = !torchOn
        // A phone without a torch must not crash the scanner.
        try {
            camera?.cameraControl?.enableTorch(torchOn)
        } catch (_: Throwable) {
        }
        findViewById<ImageButton>(R.id.btnTorch).setImageResource(
            if (torchOn) R.drawable.ic_bolt_on else R.drawable.ic_bolt
        )
        // S-M3: the torch is part of the draft now.
        saveBookDraft()
    }

    private fun startCamera() {
        // One bind at a time — onResume calls this too, and the
        // provider future from onCreate may still be pending.
        if (cameraStarting || cameraBound) return
        cameraStarting = true
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            cameraStarting = false
            // Never bind while this screen is not visible — a
            // late provider result after the user left must not
            // grab the camera in the background. onResume will
            // call startCamera again when they come back.
            if (!cameraResumed || isFinishing || isDestroyed) return@addListener
            try {
                val cameraProvider = cameraProviderFuture.get()
                this.cameraProvider = cameraProvider
                val preview = Preview.Builder()
                    // The sensor's native 4:3 aspect, landscape —
                    // the widest field of view for a spread.
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .build().also {
                        it.setSurfaceProvider(findViewById<PreviewView>(R.id.previewView).surfaceProvider)
                    }
                // ORIGINAL CAMERA QUALITY: MAXIMIZE_QUALITY, JPEG
                // 100, full sensor resolution.
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(100)
                    .build().also {
                        it.flashMode = ImageCapture.FLASH_MODE_AUTO
                    }
                // No live spine analysis (v0.1.71): the spine
                // line is MANUAL only — the user drags it to
                // the fold. No analysis use case is bound, so
                // the camera opens on ANY phone and no CPU is
                // spent tracking the spine.
                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this, cameraSelector, preview, imageCapture
                )
                cameraBound = true
                try {
                    if (torchOn) camera?.cameraControl?.enableTorch(true)
                } catch (_: Throwable) {
                }
            } catch (_: Throwable) {
                Toast.makeText(this@BookScannerActivity, "Couldn't start the camera — try again", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** The preview is 4:3 fitCenter inside the full-screen
     *  PreviewView, so the sides are black bars in landscape.
     *  Only the image rect holds the book. */
    private fun previewContentRect(): RectF {
        val previewView = findViewById<PreviewView>(R.id.previewView)
        val w = previewView.width.toFloat()
        val h = previewView.height.toFloat()
        // Landscape preview: 4 wide, 3 tall.
        val contentW = h * 4f / 3f
        return if (contentW <= w) {
            RectF((w - contentW) / 2f, 0f, (w + contentW) / 2f, h)
        } else {
            val contentH = w * 3f / 4f
            RectF(0f, (h - contentH) / 2f, w, (h + contentH) / 2f)
        }
    }

    private fun captureBook() {
        val capture = imageCapture
        if (capture == null || isCapturing) {
            if (capture == null) {
                Toast.makeText(this, "Camera is not ready yet", Toast.LENGTH_SHORT).show()
            }
            return
        }
        isCapturing = true
        val photoFile = File(cacheDir, "book_capture_${System.currentTimeMillis()}.jpg")
        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()
        capture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exception: ImageCaptureException) {
                    isCapturing = false
                    runOnUiThread { Toast.makeText(this@BookScannerActivity, "Capture failed — try again", Toast.LENGTH_SHORT).show() }
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    // The shutter click (L-S4) — only on a
                    // SUCCESSFUL capture, and only when the
                    // Sound setting is on. Book has no Sound
                    // setting of its own, so the Scanner
                    // preference is read explicitly here.
                    if (ShutterSound.isOn(this@BookScannerActivity)) {
                        ShutterSound.play(this@BookScannerActivity)
                    }
                    Thread { processBookPhoto(photoFile) }.start()
                }
            }
        )
    }

    /** Small downsampled bitmap of a page file, for the
     *  fly-to-Pages thumbnail (longest side 256). Null when
     *  the file cannot be read — the caller then skips the
     *  animation and updates the count at once. */
    private fun decodeThumb(file: File): Bitmap? {
        return try {
            val options = BitmapFactory.Options()
            options.inJustDecodeBounds = true
            BitmapFactory.decodeFile(file.absolutePath, options)
            var sample = 1
            val maxSide = maxOf(options.outWidth, options.outHeight)
            while (maxSide / sample > 256) sample *= 2
            options.inJustDecodeBounds = false
            options.inSampleSize = sample
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: Throwable) {
            null
        }
    }

    /** Capture animation (v0.1.73), like a professional
     *  scanner: a thumbnail of the capture appears at the
     *  centre of the screen and flies to the Pages button,
     *  shrinking as it goes — and the count ticks up the
     *  moment it lands. Runs on the UI thread. isCapturing
     *  is released only when the animation ends, so no second
     *  capture can start mid-flight.
     *
     *  `lastBmp` (v0.1.74) is a small thumbnail of the most
     *  recent page — when the fly lands, it becomes the small
     *  persistent thumbnail beside the Pages count, like
     *  CamScanner (not just the number changing). */
    private fun playCaptureFlyAnimation(thumbBmp: Bitmap?, newCount: Int, lastBmp: Bitmap?) {
        if (thumbBmp == null) {
            isCapturing = false
            updateLabels()
            setLastPageThumb(lastBmp)
            return
        }
        val thumb = findViewById<ImageView>(R.id.ivCaptureThumb)
        val pagesBtn = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPages)
        thumb.setImageBitmap(thumbBmp)
        thumb.alpha = 1f
        thumb.scaleX = 1f
        thumb.scaleY = 1f
        thumb.translationX = 0f
        thumb.translationY = 0f
        thumb.visibility = View.VISIBLE
        // Wait for the thumbnail to be laid out (it was GONE),
        // then fly its centre onto the Pages button's centre.
        thumb.post {
            val thumbLoc = IntArray(2)
            val btnLoc = IntArray(2)
            thumb.getLocationOnScreen(thumbLoc)
            pagesBtn.getLocationOnScreen(btnLoc)
            val dx = (btnLoc[0] + pagesBtn.width / 2f) - (thumbLoc[0] + thumb.width / 2f)
            val dy = (btnLoc[1] + pagesBtn.height / 2f) - (thumbLoc[1] + thumb.height / 2f)
            thumb.animate()
                .translationXBy(dx)
                .translationYBy(dy)
                .scaleX(0.25f)
                .scaleY(0.25f)
                .alpha(0.5f)
                .setDuration(450)
                .withEndAction {
                    thumb.visibility = View.GONE
                    thumb.setImageBitmap(null)
                    thumb.translationX = 0f
                    thumb.translationY = 0f
                    thumb.scaleX = 1f
                    thumb.scaleY = 1f
                    thumb.alpha = 1f
                    try {
                        thumbBmp.recycle()
                    } catch (_: Throwable) {
                    }
                    isCapturing = false
                    updateLabels()
                    setLastPageThumb(lastBmp)
                }
                .start()
        }
    }

    /** Show `bmp` as the small persistent thumbnail beside
     *  the Pages count (v0.1.74). A null bitmap hides it.
     *  The previous thumbnail bitmap is recycled. */
    private fun setLastPageThumb(bmp: Bitmap?) {
        val lastThumb = findViewById<ImageView>(R.id.ivLastPageThumb)
        try {
            lastPageThumbBmp?.recycle()
        } catch (_: Throwable) {
        }
        lastPageThumbBmp = bmp
        if (bmp == null) {
            lastThumb.visibility = View.GONE
            lastThumb.setImageBitmap(null)
        } else {
            lastThumb.setImageBitmap(bmp)
            lastThumb.visibility = View.VISIBLE
        }
    }

    /** Split the spread, enhance each page, and add them in
     *  order (A then B in Double; the tapped side in Single).
     *  Runs off the UI thread — the split + enhance of two
     *  full-resolution pages takes a moment. On success the
     *  pages join the book at once and a thumbnail of the
     *  capture flies to the Pages button (v0.1.73) — the count
     *  ticks up when it lands, like a professional scanner. */
    private fun processBookPhoto(photoFile: File) {
        try {
            // Decode WITH the EXIF rotation (v0.1.103) — the
            // plain decodeFile ignored it, so on this phone the
            // spread came out in the sensor's raw orientation
            // (portrait) instead of the landscape the user held
            // it in. Splitting that portrait bitmap gave wrong
            // halves, and the A/B pages never came out as
            // proper portrait pages — "completely malfunction".
            // The main scanner hit the exact same bug (v0.1.66)
            // and this same helper fixed it there.
            val bitmap = FileUtils.decodeBitmapWithExif(photoFile.absolutePath)
            if (bitmap == null) {
                runOnUiThread {
                    isCapturing = false
                    Toast.makeText(this@BookScannerActivity, "Couldn't read that photo — try again", Toast.LENGTH_SHORT).show()
                }
                // LOW: a failed capture must not leave its file behind.
                try { photoFile.delete() } catch (_: Throwable) { }
                return
            }
            val split = DocumentDetector.splitSpread(bitmap, spineFraction)
            bitmap.recycle()
            if (split == null) {
                runOnUiThread {
                    isCapturing = false
                    Toast.makeText(this@BookScannerActivity, "Couldn't split the pages — try again", Toast.LENGTH_SHORT).show()
                }
                // LOW: the capture file is never reached by the
                // success path's delete below when the split
                // fails — delete it here.
                try { photoFile.delete() } catch (_: Throwable) { }
                return
            }
            val (left, right) = split
            val newPages = mutableListOf<File>()
            // The split pages are saved RAW (v0.1.77) — no
            // filter at capture. Enhance (which the Book flow
            // always goes through) applies NO_SHADOW once.
            // Filtering here AND in Enhance stacked the filter
            // and the pages came out overexposed.
            if (doubleMode || selectedSide == SpineLineView.SIDE_LEFT) {
                val file = File(cacheDir, "book_page_${System.currentTimeMillis()}_a.jpg")
                // S-M14: check the compress result — a failed
                // write used to leave an empty file that the
                // batch accepted, failing only later in the PDF
                // tiers with no indication which page broke.
                var wrote = false
                try {
                    FileOutputStream(file).use { wrote = left.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                } catch (_: Throwable) {
                    wrote = false
                }
                if (wrote && file.exists() && file.length() > 0) {
                    newPages.add(file)
                } else {
                    try { file.delete() } catch (_: Throwable) { }
                }
            }
            if (doubleMode || selectedSide == SpineLineView.SIDE_RIGHT) {
                val file = File(cacheDir, "book_page_${System.currentTimeMillis()}_b.jpg")
                var wrote = false
                try {
                    FileOutputStream(file).use { wrote = right.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                } catch (_: Throwable) {
                    wrote = false
                }
                if (wrote && file.exists() && file.length() > 0) {
                    newPages.add(file)
                } else {
                    try { file.delete() } catch (_: Throwable) { }
                }
            }
            left.recycle()
            right.recycle()
            photoFile.delete()
            if (newPages.isEmpty()) {
                runOnUiThread {
                    isCapturing = false
                    Toast.makeText(this@BookScannerActivity, "Couldn't save the pages — try again", Toast.LENGTH_SHORT).show()
                }
                return
            }
            // S-M1: one side can fail while the other saves
            // (a failed compress above drops just that side),
            // and the old code only reported a total failure.
            // Say so when fewer pages saved than the mode
            // asked for — Double expects 2, Single expects 1.
            // Full success shows no toast.
            val expectedPages = if (doubleMode) 2 else 1
            val partialSplit = newPages.size < expectedPages
            // The spine line stays where the user put it
            // (manual only) — it is not reset between spreads.
            // A small thumbnail of the first new page, for the
            // fly-to-Pages animation, and one of the most
            // recent page, for the small persistent thumbnail
            // beside the count (v0.1.74) — both decoded here,
            // off the UI thread, so the animation never
            // hitches.
            val thumbBmp = decodeThumb(newPages[0])
            val lastBmp = decodeThumb(newPages.last())
            runOnUiThread {
                pages.addAll(newPages)
                // Freshly split pages are raw — each is its own
                // raw source (v0.1.77).
                for (file in newPages) rawPaths[file.absolutePath] = file.absolutePath
                saveBookDraft()
                // S-M1: one side failed — say so (the page
                // that did save is still added, above).
                if (partialSplit) {
                    Toast.makeText(
                        this@BookScannerActivity,
                        "Saved ${newPages.size} of $expectedPages page(s) — one side couldn't be saved",
                        Toast.LENGTH_LONG
                    ).show()
                }
                // The count ticks up only when the thumbnail
                // lands on the Pages button (v0.1.73) — the
                // fly animation finishes that (or, if the
                // thumbnail could not be made, right away).
                playCaptureFlyAnimation(thumbBmp, newPages.size, lastBmp)
            }
        } catch (_: Throwable) {
            // LOW: a failed capture must not leave its file behind.
            try { photoFile.delete() } catch (_: Throwable) { }
            runOnUiThread {
                isCapturing = false
                Toast.makeText(this@BookScannerActivity, "Something went wrong — try again", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateLabels() {
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPages).text =
            "Pages (${pages.size})"
        findViewById<View>(R.id.btnSavePdf).visibility =
            if (pages.isNotEmpty()) View.VISIBLE else View.GONE
        // No pages left (saved / discarded) — the small
        // thumbnail beside the count goes away too.
        if (pages.isEmpty()) {
            val lastThumb = findViewById<ImageView>(R.id.ivLastPageThumb)
            lastThumb.visibility = View.GONE
            lastThumb.setImageBitmap(null)
            try {
                lastPageThumbBmp?.recycle()
            } catch (_: Throwable) {
            }
            lastPageThumbBmp = null
        }
    }

    /** Book → Filter (Enhance) for the first page, with
     *  "Apply to all pages" already ticked. The Enhance screen
     *  lets the user swipe through every page, pick a filter
     *  per page (or one for all), and re-crop a page. */
    private fun openBookEnhance() {
        // S-M10: a double-tap on Pages / Save PDF used to
        // open Enhance twice. Cleared by the Enhance result.
        if (enhanceInFlight) return
        if (pages.isEmpty()) {
            Toast.makeText(this, "Scan at least one page first", Toast.LENGTH_SHORT).show()
            return
        }
        enhanceInFlight = true
        val intent = Intent(this, EnhanceActivity::class.java)
        // S-M4: the document name travels to Enhance, so a
        // name from an earlier run is kept, not re-invented.
        docName?.let { intent.putExtra(EnhanceActivity.EXTRA_DOC_NAME, it) }
        // Enhance works from the RAW files (v0.1.77) — a page
        // already enhanced must be filtered from its raw
        // source, never from the filtered file.
        intent.putExtra(EnhanceActivity.EXTRA_IMAGE_PATH, rawPathFor(pages[0]))
        intent.putStringArrayListExtra(
            EnhanceActivity.EXTRA_PAGE_PATHS,
            ArrayList(pages.map { rawPathFor(it) })
        )
        intent.putExtra(EnhanceActivity.EXTRA_APPLY_ALL_CHECKED, true)
        enhanceLauncher.launch(intent)
    }

    /** Thumbnail tap (v0.1.104): show the LAST capture
     *  full-screen, so the user can check the page they just
     *  scanned without leaving the camera. */
    private fun openLastCapture() {
        if (pages.isEmpty()) return
        val last = pages.last()
        val intent = Intent(this, PagePreviewActivity::class.java)
        intent.putExtra(PagePreviewActivity.EXTRA_PAGE_PATH, last.absolutePath)
        intent.putExtra(
            PagePreviewActivity.EXTRA_PAGE_LABEL,
            "Page ${pages.size}"
        )
        startActivity(intent)
    }

    /** Book after Enhance (v0.1.71): the Preview screen.
     *  Filters are already picked, so EXTRA_BATCH_ENHANCE is
     *  false — Save in the Preview goes straight to Export
     *  instead of opening Enhance again. The user reorders
     *  (long-press drag), rotates, deletes, or taps a page for
     *  full-screen preview, then Saves. Back keeps the pages
     *  on the camera. */
    private fun openPagesAfterEnhance() {
        if (pages.isEmpty()) {
            Toast.makeText(this, "Scan at least one page first", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, PagesActivity::class.java)
        intent.putStringArrayListExtra(
            PagesActivity.EXTRA_PAGE_PATHS,
            ArrayList(pages.map { it.absolutePath })
        )
        // v0.1.364 (M7): the raw file behind each page, so a
        // Pages rotate can turn the raw + overlay with the
        // page (re-Enhance filters from the raw).
        intent.putStringArrayListExtra(
            PagesActivity.EXTRA_RAW_PATHS,
            ArrayList(pages.map { rawPathFor(it) })
        )
        intent.putExtra(PagesActivity.EXTRA_DOC_NAME, docName)
        intent.putExtra(PagesActivity.EXTRA_BATCH_ENHANCE, false)
        pagesLauncher.launch(intent)
    }

    private fun openPages() {
        // Pages now goes through the Filter (Enhance) screen
        // first (v0.1.71) — a book page gets its filters and
        // menus there, then the Preview opens.
        openBookEnhance()
    }

    private fun saveAsPdf() {
        // Save PDF (v0.1.104, H18 fix): through Enhance first,
        // exactly like the Pages button — so the saved PDF is
        // filtered like the Pages flow instead of exporting
        // raw unfiltered pages. Enhance's result opens Pages
        // (openPagesAfterEnhance), whose Save goes to Export,
        // so the destination — a saved PDF — is unchanged.
        // openBookEnhance() already warns when no page exists.
        openBookEnhance()
    }
}
