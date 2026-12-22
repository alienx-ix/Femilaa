package com.hakunaa.app.scanner

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.femilaa.app.R
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.SharedFiles
import com.hakunaa.app.pdf.PdfTools
import java.io.File
import kotlin.concurrent.Volatile
import com.hakunaa.app.core.StatusBar

/**
 * Export-quality picker — its OWN SCREEN, not a dialog over the
 * camera. (v0.1.39 showed it as a dialog: the camera kept
 * running and even auto-capturing behind it. Now the scanner
 * activity stops while this screen is open, so no scan runs in
 * the background — the camera is released by the lifecycle.)
 *
 * The user picks one of three tiers, each shown with its REAL
 * file size (the three PDFs are built first, then the options
 * appear with the measured sizes). Each tier is a card: tap
 * the card to SELECT it (Sky Blue border + tint + filled
 * radio), tap its View button to preview that PDF in an
 * external viewer, and tap Save Selected in the pinned bottom
 * bar to save the selected tier. Back asks first, as before.
 *
 * - Original Quality: full camera resolution, JPEG 95 — the
 *   biggest file, the best quality.
 * - Compressed: 2000 px / JPEG 80 — balanced, crisp at print
 *   size (the previous default, and the default selection).
 * - Extreme Compress: 1200 px / JPEG 60 — smallest file, for
 *   sharing over WhatsApp or slow connections.
 *
 * Only the chosen file is saved (Documents/Femilaa, with the
 * document name); the other two temp files are deleted.
 * On save, a Saved popup (SavedDialog style, Sky Blue)
 * confirms the file and its Documents/Femilaa location,
 * with View / Done — the callers no longer toast on
 * RESULT_OK, so the popup is the one confirmation.
 * Cancelling (back / Back) asks first (v0.1.67, CamScanner-
 * style): "Are you sure to discard this image?" for a single
 * page, "Are you sure to discard all N pages?" for a batch,
 * with Discard / Cancel. Discard deletes the temp PDFs and
 * returns RESULT_DISCARD, so the scanner drops the pages and
 * the camera comes back fresh (no "N page(s) • Done" left at
 * the bottom). Cancel stays on the export screen.
 */
class PdfExportActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PAGE_PATHS = "page_paths"
        const val EXTRA_DOC_NAME = "doc_name"
        const val EXTRA_FILE_NAME = "file_name"
        const val EXTRA_SIZE_BYTES = "size_bytes"
        /** Returned when the user confirms discarding the pages on the export screen. */
        const val RESULT_DISCARD = 1001

        /** v0.1.364 (Low): token of the save thread still
         *  running in THIS process. A recreated instance
         *  waiting on that save must not time out into a
         *  retry (a second MediaStore copy) while the old
         *  thread is alive — it keeps waiting for the
         *  receipt instead. Null after process death, where
         *  the receipt / MediaStore row check is the guard. */
        @Volatile
        private var activeSaveToken: String? = null
    }

    enum class Tier(val note: String) {
        ORIGINAL("Full camera quality — largest file"),
        COMPRESSED("Balanced — crisp at print size"),
        EXTREME("Smallest file — for sharing")
    }

    private var built: List<Pair<Tier, File>> = emptyList()
    private var safeName = "Femilaa Scan"
    private var finished = false
    private var pageCount = 0
    /** Currently selected tier (null until showOptions runs). */
    private var selectedTier: Tier? = null
    /** Tier picked before a rotation (restored in showOptions). */
    private var restoredTier: Tier? = null
    /** Card + radio per tier, built in showOptions. */
    private var tierRows: Map<Tier, TierRow> = emptyMap()

    /** Resolved views of one tier card. */
    private data class TierRow(val card: MaterialCardView, val radio: ImageView)
    /** View ids of one tier card. */
    private data class TierBinding(
        val rowId: Int, val sizeId: Int, val noteId: Int,
        val radioId: Int, val viewId: Int
    )
    private var discardDialog: Dialog? = null
    /** The saved file behind the confirmation popup. */
    private var savedDialog: Dialog? = null
    private var savedUri: Uri? = null
    private var savedFileName: String? = null
    private var savedSizeBytes: Long = 0L
    /** RESULT_OK sent exactly once (popup dismiss / fallback). */
    private var resultSent = false
    /** S-H1: a save in flight across a recreation (the screen
     *  is portrait-locked, so this is a non-rotation recreation
     *  — process death, locale change, multi-window). The old
     *  instance's runOnUiThread callback is dropped, so the new
     *  instance waits for the outcome instead: the save thread
     *  writes a receipt (and the MediaStore row itself) that
     *  this instance polls for, then adopts the saved file
     *  without re-saving. */
    private var saving = false
    private var savingTier: Tier? = null
    private var savingSize: Long = 0L
    /** v0.1.364 (Low): this save's receipt token — a late
     *  receipt from an earlier save can never be adopted as
     *  a later save's outcome. */
    private var savingToken: String? = null
    private val saveWaitHandler = Handler(Looper.getMainLooper())
    private var saveWaitRunnable: Runnable? = null
    private var saveWaitAttempts = 0

    /** Unique per-session export files (M-S5): two Export
     *  screens must never share filenames, so a backing-out
     *  build cannot delete or overwrite the new screen's
     *  temps. */
    private val sessionTag = System.currentTimeMillis().toString()
    private var sessionFiles: List<File> = emptyList()
    @Volatile private var buildCancelled = false
    /** H-4: the pages this export was built from, kept so a
     *  retry can rebuild the tiers if a tier file is gone
     *  (instead of failing forever on a deleted file). */
    private var exportPages: List<File> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_export)

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener {
            askDiscard()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                askDiscard()
            }
        })

        val paths = intent.getStringArrayListExtra(EXTRA_PAGE_PATHS) ?: arrayListOf()
        val docName = intent.getStringExtra(EXTRA_DOC_NAME) ?: "Femilaa Scan"
        safeName = docName.replace(Regex("[^A-Za-z0-9 _.-]"), "_")
        val pages = paths.map { File(it) }.filter { it.exists() }
        if (pages.isEmpty()) {
            Toast.makeText(this, "No pages to export", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        pageCount = pages.size
        // H-4: keep the pages for a rebuild-on-retry (below).
        exportPages = pages

        // Restore after rotation (M-S8): a finished build
        // comes back with its files and shows the options
        // at once. A mid-build restore restarts the build —
        // the old thread is cancelled in onDestroy, and the
        // new build uses a new session tag, so the two
        // never share files.
        savedInstanceState?.let { state ->
            safeName = state.getString("safe_name", safeName)
            pageCount = state.getInt("page_count", pageCount)
            // H-4: the pages, so a rebuild-on-retry works
            // after a recreation too (not just in this
            // instance).
            state.getStringArrayList("export_pages")?.let { saved ->
                exportPages = saved.map { File(it) }.filter { it.exists() }
            }
            sessionFiles = state.getStringArrayList("session_files")
                ?.map { File(it) }?.filter { it.exists() } ?: emptyList()
            val restored = state.getStringArrayList("built")?.mapNotNull { entry ->
                val sep = entry.indexOf('|')
                if (sep < 0) return@mapNotNull null
                val tier = try {
                    Tier.valueOf(entry.substring(0, sep))
                } catch (_: Throwable) {
                    return@mapNotNull null
                }
                val file = File(entry.substring(sep + 1))
                if (file.exists()) tier to file else null
            } ?: emptyList()
            if (restored.isNotEmpty()) {
                built = restored
                for ((_, f) in restored) {
                    try { CacheManager.markInUse(f) } catch (_: Throwable) { }
                }
                restoredTier = state.getString("selected_tier")?.let {
                    try { Tier.valueOf(it) } catch (_: Throwable) { null }
                }
                showOptions()
            }
            // A save that already succeeded before a rotation:
            // keep the saved file (do NOT rebuild or re-save)
            // and re-show the confirmation popup for it.
            state.getString("saved_uri")?.let { uriString ->
                try {
                    savedUri = Uri.parse(uriString)
                    savedFileName = state.getString("saved_name")
                    savedSizeBytes = state.getLong("saved_size", 0L)
                    finished = true
                } catch (_: Throwable) { }
            }
        }

        // Bottom bar: Back asks first (as the old Cancel did);
        // Save Selected saves whichever tier is selected.
        findViewById<View>(R.id.btnBackExport).setOnClickListener { askDiscard() }
        findViewById<View>(R.id.btnSaveSelected).setOnClickListener {
            val tier = selectedTier
            val file = tier?.let { built.toMap()[it] }
            if (tier != null && file != null) saveChosen(tier, file)
        }
        // S-H1: a save that was in flight when this instance
        // was recreated — wait for its outcome (receipt /
        // MediaStore row) instead of dropping it and letting
        // the user save again into a second copy.
        if (savedInstanceState?.getBoolean("saving", false) == true && savedUri == null) {
            savingTier = savedInstanceState.getString("saving_tier")?.let {
                try { Tier.valueOf(it) } catch (_: Throwable) { null }
            }
            savingSize = savedInstanceState.getLong("saving_size", 0L)
            savingToken = savedInstanceState.getString("saving_token")
            saving = true
            finished = true
            waitForSaveOutcome()
        }
        // A save that already succeeded before a rotation:
        // never rebuild, never re-save — just show the
        // confirmation popup again for the saved file.
        if (savedUri != null) {
            showSavedDialog()
        } else if (built.isEmpty()) {
            buildVariants(pages)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            "built",
            ArrayList(built.map { (tier, file) -> "${tier.name}|${file.absolutePath}" })
        )
        outState.putStringArrayList(
            "session_files", ArrayList(sessionFiles.map { it.absolutePath })
        )
        outState.putString("safe_name", safeName)
        outState.putInt("page_count", pageCount)
        // H-4: the pages, so a rebuild-on-retry works after a
        // recreation too.
        outState.putStringArrayList(
            "export_pages", ArrayList(exportPages.map { it.absolutePath })
        )
        selectedTier?.let { outState.putString("selected_tier", it.name) }
        // A save that already succeeded: restore the popup
        // for it after a rotation (never re-save).
        savedUri?.let { outState.putString("saved_uri", it.toString()) }
        savedFileName?.let { outState.putString("saved_name", it) }
        outState.putLong("saved_size", savedSizeBytes)
        // S-H1: a save in flight — the new instance waits for
        // its outcome instead of dropping it.
        outState.putBoolean("saving", saving)
        savingTier?.let { outState.putString("saving_tier", it.name) }
        outState.putLong("saving_size", savingSize)
        savingToken?.let { outState.putString("saving_token", it) }
    }

    private fun buildVariants(pages: List<File>) {
        Thread {
            try {
                val variants = listOf(
                    Tier.ORIGINAL to File(cacheDir, "export_original_${sessionTag}.pdf"),
                    Tier.COMPRESSED to File(cacheDir, "export_compressed_${sessionTag}.pdf"),
                    Tier.EXTREME to File(cacheDir, "export_extreme_${sessionTag}.pdf")
                )
                sessionFiles = variants.map { it.second }
                // v0.1.358 (M10/M14): export results must not
                // be cache-cleared before Save.
                for (f in sessionFiles) {
                    try { CacheManager.markInUse(f) } catch (_: Throwable) { }
                }
                val done = mutableListOf<Pair<Tier, File>>()
                // P-M1: the tier builders return ImagePdfResult
                // (ok + the pages they had to skip) — aggregate
                // the skipped pages across tiers and report them
                // once, after the loop.
                val skipped = mutableListOf<String>()
                for ((tier, file) in variants) {
                    // M-S5: stop early if this screen is gone —
                    // a backing-out build must not keep writing
                    // files (or post results) for a dead screen.
                    if (buildCancelled || isFinishing || isDestroyed) return@Thread
                    val result = when (tier) {
                        Tier.ORIGINAL -> PdfTools.imageToPdfOriginal(pages, file)
                        Tier.COMPRESSED -> PdfTools.imageToPdfOptimized(pages, file)
                        Tier.EXTREME -> PdfTools.imageToPdfExtreme(pages, file)
                    }
                    if (buildCancelled || isFinishing || isDestroyed) {
                        try { file.delete() } catch (_: Throwable) { }
                        return@Thread
                    }
                    skipped.addAll(result.skipped)
                    if (result.ok && file.exists()) done.add(tier to file)
                }
                runOnUiThread {
                    if (buildCancelled || isFinishing || isDestroyed) return@runOnUiThread
                    if (done.isEmpty()) {
                        Toast.makeText(this, "Couldn't make the PDF — try again", Toast.LENGTH_SHORT).show()
                        finish()
                        return@runOnUiThread
                    }
                    built = done
                    // P-M1: one toast for the whole build, only
                    // when a page was actually skipped. The
                    // same page can be skipped by every tier,
                    // so count distinct pages, not tier reports.
                    val skippedPages = skipped.distinct()
                    if (skippedPages.isNotEmpty()) {
                        Toast.makeText(
                            this,
                            "${skippedPages.size} page(s) couldn't be added to the PDF",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    showOptions()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    if (buildCancelled || isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "Couldn't make the PDF — try again", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()
    }

    private fun showOptions() {
        findViewById<View>(R.id.layoutPreparing).visibility = View.GONE
        findViewById<View>(R.id.layoutOptions).visibility = View.VISIBLE
        val byTier = built.toMap()
        val bindings = mapOf(
            Tier.ORIGINAL to TierBinding(
                R.id.rowOriginal, R.id.tvOriginalSize, R.id.tvOriginalNote,
                R.id.ivOriginalRadio, R.id.btnViewOriginal
            ),
            Tier.COMPRESSED to TierBinding(
                R.id.rowCompressed, R.id.tvCompressedSize, R.id.tvCompressedNote,
                R.id.ivCompressedRadio, R.id.btnViewCompressed
            ),
            Tier.EXTREME to TierBinding(
                R.id.rowExtreme, R.id.tvExtremeSize, R.id.tvExtremeNote,
                R.id.ivExtremeRadio, R.id.btnViewExtreme
            )
        )
        val rows = mutableMapOf<Tier, TierRow>()
        for ((tier, b) in bindings) {
            val card = findViewById<MaterialCardView>(b.rowId)
            val file = byTier[tier]
            if (file == null) {
                // That tier failed to build — hide its card.
                card.visibility = View.GONE
                continue
            }
            card.visibility = View.VISIBLE
            findViewById<TextView>(b.sizeId).text = FileUtils.formatSize(file.length())
            findViewById<TextView>(b.noteId).text = tier.note
            // Tap the card = SELECT it (does NOT save). The View
            // button is clickable, so its tap never reaches here.
            card.setOnClickListener { selectTier(tier) }
            findViewById<View>(b.viewId).setOnClickListener { viewPdf(file) }
            rows[tier] = TierRow(card, findViewById(b.radioId))
        }
        tierRows = rows
        // Default selection: the tier picked before a rotation
        // if it built, else Compressed first, then Original,
        // then Extreme — whichever built. Selection never
        // points at a hidden/missing file.
        val def = restoredTier?.takeIf { byTier[it] != null }
            ?: listOf(Tier.COMPRESSED, Tier.ORIGINAL, Tier.EXTREME)
                .firstOrNull { byTier[it] != null }
        restoredTier = null
        if (def != null) selectTier(def)
        // L-3: a rebuild (H-4) ends here — the Save button is
        // usable again. (On a first build it was never disabled.)
        setSaveButtonIdle()
    }

    /** L-3: the Save button's state while a save is running
     *  (disabled + "Saving…") versus idle ("Save Selected").
     *  Every exit from saving restores the idle state — see
     *  saveChosen's failure paths, waitForSaveOutcome's
     *  timeout, and adoptSaved. */
    private fun setSaveButtonSaving() {
        findViewById<MaterialButton>(R.id.btnSaveSelected).apply {
            isEnabled = false
            text = "Saving…"
        }
    }

    private fun setSaveButtonIdle() {
        findViewById<MaterialButton>(R.id.btnSaveSelected).apply {
            isEnabled = true
            text = "Save Selected"
        }
    }

    /** Select a tier: Sky Blue 2dp border + light tint +
     *  filled radio on the chosen card, plain 1dp border +
     *  hollow radio on the rest. A tier that did not build
     *  can never be selected. */
    private fun selectTier(tier: Tier) {
        if (built.toMap()[tier] == null) return
        selectedTier = tier
        val density = resources.displayMetrics.density
        for ((t, views) in tierRows) {
            val selected = (t == tier)
            views.card.strokeWidth = ((if (selected) 2 else 1) * density).toInt()
            views.card.strokeColor = getColor(
                if (selected) R.color.scanner_sky_blue else R.color.femilaa_outline
            )
            views.card.setCardBackgroundColor(
                // L-6: the app surface colour, not hardcoded
                // white — identical on today's light theme
                // (femilaa_surface is #FFFFFF), and correct if
                // a dark theme ever applies to this screen.
                if (selected) Color.parseColor("#E1F3FE") else getColor(R.color.femilaa_surface)
            )
            views.radio.setImageResource(
                if (selected) R.drawable.ic_radio_checked
                else R.drawable.ic_radio_unchecked
            )
        }
    }

    /** Preview one built tier in an external PDF viewer (the
     *  app has no built-in PDF reader). Mirrors
     *  FilesActivity.viewFile: FileProvider URI, no chooser
     *  wrapper — opens straight in the default viewer.
     *  View never changes the selection and never saves. */
    private fun viewPdf(file: File) {
        // v0.1.363: background share preparation.
        SharedFiles.uriForAsync(this, file) { uri ->
            if (isFinishing || isDestroyed) return@uriForAsync
            try {
                if (uri == null) throw IllegalStateException()
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/pdf")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            } catch (_: Throwable) {
                Toast.makeText(this, "No app can open PDF files", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveChosen(tier: Tier, chosen: File) {
        // Prevent double taps saving twice.
        if (finished || saving) return
        // H-4: the tier file is gone — the old instance's
        // save thread deleted it before its outcome was
        // adopted (a slow save + a poll timeout, or a second
        // recreation). Rebuild the tiers instead of failing
        // forever on a deleted file; the pages are still
        // here, so the export is recoverable. While the
        // rebuild runs the Save button is disabled (built is
        // empty, and showOptions re-enables it when the
        // rebuild lands).
        if (!chosen.exists()) {
            if (exportPages.isEmpty()) {
                Toast.makeText(this, "Couldn't make the PDF — try again", Toast.LENGTH_SHORT).show()
                return
            }
            finished = false
            saving = false
            built = emptyList()
            selectedTier = null
            findViewById<View>(R.id.layoutPreparing).visibility = View.VISIBLE
            findViewById<View>(R.id.layoutOptions).visibility = View.GONE
            findViewById<MaterialButton>(R.id.btnSaveSelected).apply {
                isEnabled = false
                text = "Preparing…"
            }
            Toast.makeText(this, "Rebuilding PDF — please wait", Toast.LENGTH_SHORT).show()
            buildVariants(exportPages)
            return
        }
        // v0.1.364 (Low): a previous save that timed out may
        // still land late — adopt its receipt/row instead of
        // saving a second copy, and if its thread is still
        // alive in this process, wait for it rather than
        // starting another save beside it.
        val prevToken = savingToken
        if (prevToken != null) {
            val late = readSaveReceipt()
            if (late != null && late.fourth == prevToken) {
                adoptSaved(late.first, late.second, late.third)
                return
            }
            val lateRow = findSavedUri("$safeName.pdf", savingSize)
            if (lateRow != null) {
                adoptSaved(lateRow, "$safeName.pdf", savingSize)
                return
            }
            if (activeSaveToken == prevToken) {
                saving = true
                finished = true
                waitForSaveOutcome()
                return
            }
        }
        finished = true
        saving = true
        savingTier = tier
        savingSize = chosen.length()
        val token = java.util.UUID.randomUUID().toString()
        savingToken = token
        activeSaveToken = token
        // L-3: disable the Save button and show "Saving…"
        // on it while the save runs (the guard above used
        // to ignore taps silently, with no feedback).
        setSaveButtonSaving()
        // S-H1: drop any stale receipt from an earlier save —
        // the receipt below must belong to THIS save only.
        clearSaveReceipt()
        Thread {
            try {
                val outName = "$safeName.pdf"
                val uri = MediaStoreSaver.save(
                    this, chosen, MediaStoreSaver.Kind.DOCUMENT, outName
                )
                val size = chosen.length()
                if (uri != null) {
                    // S-H1: record the outcome DURABLY before
                    // touching the UI — a recreation between
                    // here and the runOnUiThread post used to
                    // drop the save entirely (and a retry then
                    // made a second MediaStore copy).
                    writeSaveReceipt(uri, outName, size, token)
                    // H-4: do NOT delete the temps here. The
                    // runOnUiThread callback below may never
                    // run (a recreation drops it), and a
                    // recreated instance polling past ~10 s
                    // would then find its tier file gone and
                    // fail every retry. The temps are deleted
                    // only once the outcome is adopted — in
                    // the callback below, or by the adopting
                    // instance (adoptSaved).
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        saving = false
                        savingToken = null
                        clearSaveReceipt()
                        savedUri = uri
                        savedFileName = outName
                        savedSizeBytes = size
                        deleteTemps()
                        showSavedDialog()
                    }
                } else {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        finished = false
                        saving = false
                        savingToken = null
                        // L-3: the button comes back on every
                        // failure path — a stuck-disabled Save
                        // button is worse than a double tap.
                        setSaveButtonIdle()
                        Toast.makeText(this, "Save failed — try again", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    finished = false
                    saving = false
                    savingToken = null
                    // L-3: see above — re-enable on failure.
                    setSaveButtonIdle()
                    Toast.makeText(this, "Save failed — try again", Toast.LENGTH_SHORT).show()
                }
            } finally {
                // v0.1.364 (Low): this save is no longer in
                // flight (its receipt, if any, is already
                // written) — a waiting instance may now
                // conclude from the receipt/row alone.
                if (activeSaveToken == token) activeSaveToken = null
            }
        }.start()
    }

    /** S-H1: the save receipt — written by the save thread
     *  the moment the MediaStore copy succeeds, read by a
     *  recreated instance waiting for that save's outcome.
     *  Only ever consulted when a restored bundle says a
     *  save was in flight, so a stale receipt can never
     *  affect a fresh export screen. */
    private fun receiptPrefs() =
        getSharedPreferences("pdf_export_receipt", MODE_PRIVATE)

    private fun writeSaveReceipt(
        uri: Uri, name: String, size: Long, token: String
    ) {
        try {
            receiptPrefs().edit()
                .putString("uri", uri.toString())
                .putString("name", name)
                .putLong("size", size)
                .putString("token", token)
                .commit()
        } catch (_: Throwable) {
        }
    }

    /** Receipt + the token of the save that wrote it. */
    private data class SaveReceipt(
        val first: Uri, val second: String,
        val third: Long, val fourth: String?
    )

    private fun readSaveReceipt(): SaveReceipt? {
        return try {
            val prefs = receiptPrefs()
            val uriString = prefs.getString("uri", null) ?: return null
            val name = prefs.getString("name", null) ?: return null
            SaveReceipt(
                Uri.parse(uriString), name,
                prefs.getLong("size", 0L),
                prefs.getString("token", null)
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** The receipt only when it belongs to the save this
     *  instance is waiting on (a null [savingToken] is a
     *  pre-token bundle — accept, as before). */
    private fun matchingReceipt(): SaveReceipt? {
        val receipt = readSaveReceipt() ?: return null
        val token = savingToken ?: return receipt
        return if (receipt.fourth == token) receipt else null
    }

    private fun clearSaveReceipt() {
        try { receiptPrefs().edit().clear().commit() } catch (_: Throwable) { }
    }

    /** S-H1: find the completed MediaStore row for a save
     *  (not pending — a row appears with IS_PENDING=1 at
     *  insert time, before the copy finishes). Matched by
     *  name + size, and only inside Documents/Femilaa, so
     *  an older same-name file is not mistaken for this
     *  save. Null when no such row exists yet. L-8: rows
     *  are read newest-first (DATE_MODIFIED DESC), so when
     *  several same-name+same-size files exist, the most
     *  recent one — this save — is adopted, not an older
     *  copy that happens to come first. */
    private fun findSavedUri(displayName: String, sizeBytes: Long): Uri? {
        return try {
            val collection =
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATE_MODIFIED
            )
            val selection =
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                    "${MediaStore.MediaColumns.SIZE}=? AND " +
                    "${MediaStore.MediaColumns.IS_PENDING}=0"
            val args = arrayOf(displayName, sizeBytes.toString())
            val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            contentResolver.query(collection, projection, selection, args, sortOrder)?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val relPath = if (pathIndex >= 0) cursor.getString(pathIndex) ?: "" else ""
                    if (relPath.startsWith(MediaStoreSaver.Kind.DOCUMENT.folder)) {
                        val id = cursor.getLong(idIndex)
                        return Uri.withAppendedPath(collection, id.toString())
                    }
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** S-H1: wait for a save that was in flight across a
     *  recreation. The Save button stays disabled and Back /
     *  Discard stay blocked until the outcome lands — the
     *  user can neither re-save into a second copy nor
     *  discard a save that already succeeded. If the old
     *  save never lands (process died, or it failed), the
     *  screen unblocks after ~10 s and the user retries
     *  with the tier file still intact (see S-H6). */
    private fun waitForSaveOutcome() {
        saveWaitAttempts = 0
        // L-3: the Save button shows the save in progress
        // while this instance waits for the old one's outcome.
        setSaveButtonSaving()
        Toast.makeText(this, "Finishing save — please wait", Toast.LENGTH_SHORT).show()
        val check = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                // v0.1.364 (Low): only THIS save's receipt —
                // a late receipt from an earlier save is not
                // this save's outcome.
                val receipt = matchingReceipt()
                if (receipt != null) {
                    adoptSaved(receipt.first, receipt.second, receipt.third)
                    return
                }
                val found = findSavedUri("$safeName.pdf", savingSize)
                if (found != null) {
                    adoptSaved(found, "$safeName.pdf", savingSize)
                    return
                }
                saveWaitAttempts++
                if (saveWaitAttempts >= 20) {
                    // H-4: the save may have landed between
                    // the check above and this timeout — look
                    // once more before giving up, so a slow
                    // save is adopted instead of retried into
                    // a second copy.
                    // v0.1.364 (Low): that final look now runs
                    // BEFORE clearing the receipt (the old
                    // order cleared first, so the late check
                    // could never find anything), and only a
                    // receipt belonging to this save is
                    // cleared — never a newer save's.
                    val lateReceipt = matchingReceipt()
                    if (lateReceipt != null) {
                        adoptSaved(lateReceipt.first, lateReceipt.second, lateReceipt.third)
                        return
                    }
                    val lateFound = findSavedUri("$safeName.pdf", savingSize)
                    if (lateFound != null) {
                        adoptSaved(lateFound, "$safeName.pdf", savingSize)
                        return
                    }
                    // The old save thread is still alive in
                    // this process: timing out into a retry
                    // would make a second copy when it lands.
                    // Keep waiting for its receipt instead.
                    val token = savingToken
                    if (token != null && activeSaveToken == token) {
                        saveWaitAttempts = 0
                        saveWaitHandler.postDelayed(this, 500)
                        return
                    }
                    if (matchingReceipt() != null) {
                        clearSaveReceipt()
                    }
                    saving = false
                    finished = false
                    // L-3: the button comes back on timeout —
                    // the retry must be tappable.
                    setSaveButtonIdle()
                    savingTier?.let { tier ->
                        if (built.toMap()[tier] != null) selectTier(tier)
                    }
                    Toast.makeText(this@PdfExportActivity, "Save didn't finish — try again", Toast.LENGTH_SHORT).show()
                    return
                }
                saveWaitHandler.postDelayed(this, 500)
            }
        }
        saveWaitRunnable = check
        saveWaitHandler.post(check)
    }

    /** S-H1: adopt a save whose outcome was found after a
     *  recreation — show the confirmation popup for it, the
     *  same as the owning instance would have. */
    private fun adoptSaved(uri: Uri, name: String, size: Long) {
        // v0.1.364 (Low): adopt exactly once — a duplicate
        // late callback must not re-show / re-delete.
        if (savedUri != null) return
        saveWaitHandler.removeCallbacksAndMessages(null)
        saveWaitRunnable = null
        saving = false
        savingToken = null
        clearSaveReceipt()
        savedUri = uri
        savedFileName = name
        savedSizeBytes = size
        // H-4: the save is adopted now — the tier files were
        // kept (not deleted by the old instance before
        // adoption), and the MediaStore copy is done, so
        // they are safe to clean up here. Without this, a
        // save adopted after a recreation would leave its
        // tier files behind.
        deleteTemps()
        // L-3: the button comes back (the save is done; the
        // popup is the confirmation now).
        setSaveButtonIdle()
        showSavedDialog()
    }

    /**
     * "Saved" confirmation popup (v0.1.272): the save used to
     * finish silently — setResult + finish, no popup at all —
     * so the user never saw a confirmation. Now the saved PDF
     * gets the app's established Saved-dialog treatment
     * (SavedDialog.kt style: check + name + where it went +
     * size, View / Done), in the Scanner's Sky Blue. The
     * popup is the ONE confirmation for the save: the callers
     * no longer toast on RESULT_OK. Dismissing it any way
     * (Done, Back, outside tap) returns RESULT_OK once, so
     * the caller clears the pages. The file is saved exactly
     * once — the popup never re-saves.
     */
    private fun showSavedDialog() {
        val uri = savedUri ?: run {
            finishWithSavedResult()
            return
        }
        if (savedDialog?.isShowing == true) return
        if (isFinishing || isDestroyed) return
        val density = resources.displayMetrics.density
        val accent = getColor(R.color.scanner_sky_blue)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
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
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(android.R.color.white))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Saved"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        val name = TextView(this).apply {
            text = savedFileName ?: "scan.pdf"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val details = TextView(this).apply {
            text = "${MediaStoreSaver.Kind.DOCUMENT.folder} • ${FileUtils.formatSize(savedSizeBytes)}"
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
                    setTextColor(getColor(android.R.color.white))
                    backgroundTintList = ColorStateList.valueOf(accent)
                } else {
                    setTextColor(accent)
                    backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
                    strokeColor = ColorStateList.valueOf(accent)
                    strokeWidth = (1 * density).toInt()
                }
            }
        }
        val viewBtn = actionButton("View", false)
        val doneBtn = actionButton("Done", true)
        viewBtn.setOnClickListener {
            // v0.1.363: background share preparation.
            val launch: (android.net.Uri?) -> Unit = launch@{ viewUri ->
            try {
                if (viewUri == null) throw IllegalStateException()
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(viewUri, "application/pdf")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
                // LOW: dismiss (which finishes the screen)
                // only when the viewer actually launched — the
                // old code dismissed first, so a phone with no
                // PDF viewer closed the export screen with
                // only a toast, and the user lost the dialog.
                dialog.dismiss()
            } catch (_: Throwable) {
                Toast.makeText(this, "No app can open PDF files", Toast.LENGTH_SHORT).show()
            }
            }
            if (uri.scheme == "file") {
                SharedFiles.uriForAsync(this, File(uri.path ?: "")) { prepared ->
                    if (!isFinishing && !isDestroyed) launch(prepared)
                }
            } else launch(uri)
        }
        doneBtn.setOnClickListener { dialog.dismiss() }
        buttons.addView(viewBtn)
        buttons.addView(doneBtn)
        inner.addView(icon)
        inner.addView(title)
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
        // Any dismiss (Done, Back, outside tap) returns
        // RESULT_OK exactly once — the caller clears the pages.
        dialog.setOnDismissListener {
            savedDialog = null
            finishWithSavedResult()
        }
        savedDialog = dialog
        try {
            dialog.show()
        } catch (_: Throwable) {
            // The popup could not be shown (e.g. the screen is
            // going away): fall back to a toast so the save is
            // still confirmed, and return the result as usual.
            savedDialog = null
            Toast.makeText(
                this,
                "PDF saved (${FileUtils.formatSize(savedSizeBytes)})",
                Toast.LENGTH_LONG
            ).show()
            finishWithSavedResult()
        }
    }

    /** Send RESULT_OK (file name + size, as before) exactly
     *  once, then close. Called from the popup's dismiss and
     *  from the show-failure fallback — never twice. */
    private fun finishWithSavedResult() {
        if (resultSent) return
        resultSent = true
        val data = Intent()
        savedFileName?.let { data.putExtra(EXTRA_FILE_NAME, it) }
        data.putExtra(EXTRA_SIZE_BYTES, savedSizeBytes)
        setResult(RESULT_OK, data)
        finish()
    }

    /**
     * Cancel / back (v0.1.67): ask FIRST, CamScanner-style,
     * before anything is discarded. Single page: "Are you sure
     * to discard this image?"; batch: "Are you sure to discard
     * all N pages?". Discard drops the pages (RESULT_DISCARD);
     * Cancel just closes this dialog and stays on export.
     */
    private fun askDiscard() {
        // LOW: Discard during a save used to be silently
        // ignored (discardAndFinish returns early when
        // `finished` is true) — say why instead.
        if (saving) {
            Toast.makeText(this, "Saving — please wait", Toast.LENGTH_SHORT).show()
            return
        }
        if (discardDialog?.isShowing == true) return
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_discard)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.findViewById<TextView>(R.id.tvDiscardMessage).text =
            if (pageCount <= 1) "Are you sure to discard this image?"
            else "Are you sure to discard all $pageCount pages?"
        dialog.findViewById<View>(R.id.btnDiscardCancel).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<View>(R.id.btnDiscardConfirm).setOnClickListener {
            dialog.dismiss()
            discardAndFinish()
        }
        dialog.setCancelable(true)
        discardDialog = dialog
        dialog.show()
    }

    private fun discardAndFinish() {
        if (finished) return
        finished = true
        deleteTemps()
        setResult(RESULT_DISCARD)
        finish()
    }

    private fun deleteTemps() {
        // M-S5: only this session's files (built + in-progress
        // variants) — never another Export screen's temps.
        for (file in (built.map { it.second } + sessionFiles).distinct()) {
            try { file.delete() } catch (_: Throwable) { }
        }
    }

    override fun onDestroy() {
        for (f in (built.map { it.second } + sessionFiles).distinct()) {
            try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
        }
        // M-S5: stop the build thread (it checks this flag
        // between tiers) before deleting anything.
        buildCancelled = true
        // S-H1: stop the save-outcome wait — the receipt (not
        // the callback) is what a recreated instance reads,
        // so nothing is lost by stopping the poll here.
        saveWaitHandler.removeCallbacksAndMessages(null)
        saveWaitRunnable = null
        super.onDestroy()
        // If the system killed the screen mid-build, the temps
        // are cache files and the OS clears them anyway.
        // deleteTemps() removes ONLY this session's files.
        // L-2: skip the delete when a build already succeeded
        // (built is non-empty) and no save / discard happened
        // yet — a non-rotation recreation (locale /
        // multi-window) used to delete the tier files here,
        // and the new instance had to rebuild them. The new
        // instance restores `built` from its bundle and owns
        // the files now; its own save / discard / destroy
        // cleans them up. A mid-build destroy still deletes
        // (built is empty then), so no partial pile-up.
        if (!finished && built.isEmpty()) deleteTemps()
    }
}
