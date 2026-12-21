package com.hakunaa.app.scanner

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.femilaa.app.R
import com.hakunaa.app.core.FileUtils
import java.io.File
import java.util.Collections
import com.hakunaa.app.core.StatusBar

/**
 * Pages screen — the CamScanner-style multi-page review.
 *
 * After capturing several pages (Batch mode), the user sees every
 * page as a thumbnail and can:
 * - Drag a page to reorder it (long-press the card, then drag —
 *   no arrows, the way professional scanners do it)
 * - Rotate a page 90 degrees
 * - Delete a page
 * - Add more pages (back to the camera)
 * - Save all pages as one optimized PDF (downscaled + JPEG,
 *   about 1 MB for 2 pages instead of 22 MB)
 * A Batch picks its filters at the end: on Save, the Enhance
 * screen opens for the first page with "Apply to all pages"
 * already ticked, so one filter choice covers the whole
 * batch — the professional batch workflow (CamScanner,
 * Adobe Scan, Microsoft Lens all work this way).
 */
class PagesActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PAGE_PATHS = "page_paths"
        const val EXTRA_DOC_NAME = "doc_name"
        // True when this batch comes from the main scanner in
        // Batch mode: its filters are picked at the end, on
        // Save. A Book Scan batch is already enhanced at
        // capture, so it skips this step.
        const val EXTRA_BATCH_ENHANCE = "batch_enhance"
        const val RESULT_ADD_PAGE = 2
    }

    private val pages = mutableListOf<File>()
    private var docName: String? = null
    private lateinit var adapter: PagesAdapter
    private var batchEnhance = false
    private var batchEnhanced = false
    /** M-S6: one rotate at a time — a second tap while the
     *  first thread is still writing is ignored. */
    private var rotateInProgress = false
    /** S-M1: the delete-confirmation dialog, kept so it is
     *  never shown twice at once. */
    private var deleteDialog: Dialog? = null
    /** S-M10: true while a Save launch (Enhance or Export)
     *  is in flight — a double-tap on Save used to open
     *  Enhance twice. Cleared when the launched screen
     *  returns. */
    private var saveInFlight = false

    // The filters-at-the-end step: the Enhance screen for the
    // first page, with "Apply to all pages" already ticked, so
    // the chosen filter goes to the whole batch at once.
    // Back from Enhance cancels the save — the pages stay.
    private val enhanceLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            // S-M10: the Save launch has returned.
            saveInFlight = false
            if (result.resultCode == RESULT_OK) {
                // M-S7: Enhance returns one file per page
                // (EXTRA_ENHANCED_PATHS, matched to its source
                // by EXTRA_ENHANCED_SOURCE_PATHS) — replace each
                // page in its own slot, never just pages[0].
                // Without source paths, replace in order; fall
                // back to the single-path result for old callers.
                val enhancedPaths =
                    result.data?.getStringArrayListExtra(EnhanceActivity.EXTRA_ENHANCED_PATHS)
                val sourcePaths =
                    result.data?.getStringArrayListExtra(EnhanceActivity.EXTRA_ENHANCED_SOURCE_PATHS)
                var replaced = 0
                // S-M2: a claimed-index set (like Scanner /
                // Book's applyEnhancedPages) — duplicate
                // source entries in Enhance's return used to
                // count twice, inflating `replaced` and
                // under-reporting the partial-Enhance toast.
                val claimed = mutableSetOf<Int>()
                if (enhancedPaths != null) {
                    for (i in enhancedPaths.indices) {
                        val file = File(enhancedPaths[i])
                        if (!file.exists()) continue
                        val idx = if (sourcePaths != null) {
                            val src = sourcePaths.getOrNull(i) ?: continue
                            pages.indexOfFirst { it.absolutePath == src }
                        } else {
                            // Positional fallback: i-th result
                            // replaces the i-th page.
                            if (i < pages.size) i else -1
                        }
                        if (idx < 0 || idx in claimed) continue
                        claimed.add(idx)
                        pages[idx] = file
                        adapter.notifyItemChanged(idx)
                        replaced++
                    }
                }
                if (replaced == 0) {
                    val enhancedPath =
                        result.data?.getStringExtra(EnhanceActivity.EXTRA_ENHANCED_PATH)
                    if (enhancedPath != null && pages.isNotEmpty()) {
                        val file = File(enhancedPath)
                        if (file.exists()) {
                            pages[0] = file
                            adapter.notifyItemChanged(0)
                            replaced++
                        }
                    }
                }
                docName = result.data?.getStringExtra("doc_name") ?: docName
                updateTitle()
                // M-S7: a null/absent enhanced path used to set
                // batchEnhanced=true and open Export anyway —
                // now it stays on the pages screen with a toast.
                if (replaced > 0) {
                    batchEnhanced = true
                    // S-M8: a partial Enhance used to proceed to
                    // Export silently, with a mix of enhanced
                    // and raw pages. Say how many pages failed,
                    // so the user knows some pages are unfiltered.
                    if (replaced < pages.size) {
                        val failed = pages.size - replaced
                        Toast.makeText(
                            this,
                            "Enhanced $replaced of ${pages.size} pages — $failed page(s) kept the original",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    openExport()
                } else {
                    Toast.makeText(
                        this, "Enhance didn't return a page — nothing saved",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

    // Export is a separate screen; on save, report back to the
    // camera with the saved file name, then close. On cancel,
    // stay here with the pages kept. On discard (user confirmed
    // on the export screen, v0.1.67), report it up so the
    // camera drops the pages too (v0.1.69, Batch Preview flow).
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            // S-M10: the Save launch has returned.
            saveInFlight = false
            if (result.resultCode == RESULT_OK) {
                val fileName = result.data?.getStringExtra(PdfExportActivity.EXTRA_FILE_NAME)
                    ?: "scan.pdf"
                val sizeBytes = result.data?.getLongExtra(PdfExportActivity.EXTRA_SIZE_BYTES, 0L)
                    ?: 0L
                val size = FileUtils.formatSize(sizeBytes)
                findViewById<TextView>(R.id.tvStatus).text =
                    "Done — $fileName saved (${pages.size} page(s), $size)"
                // v0.1.272: the Saved popup on the export screen
                // is the one confirmation — no toast here too.
                val data = Intent()
                data.putExtra("saved_pdf", fileName)
                setResult(RESULT_OK, data)
                finish()
            } else if (result.resultCode == PdfExportActivity.RESULT_DISCARD) {
                setResult(PdfExportActivity.RESULT_DISCARD)
                finish()
            }
        }

    /** The pages as they stand now, for the caller: when
     *  this screen closes (back, Add Page, or the last page
     *  deleted), the caller must get the updated list — a
     *  delete or a reorder made here has to stick, not come
     *  back the next time the pages are opened (v0.1.90). */
    private fun pagesResultData(): Intent {
        val data = Intent()
        data.putStringArrayListExtra(
            EXTRA_PAGE_PATHS,
            ArrayList(pages.map { it.absolutePath })
        )
        return data
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pages)

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            setResult(RESULT_CANCELED, pagesResultData())
            finish()
        }

        // C-3 (2026-12-06): system Back / gesture Back used to
        // finish with the default RESULT_CANCELED and NO intent,
        // so the caller never synced — every delete / reorder
        // made here silently reverted, and the resurrected list
        // pointed at files already deleted on disk. System Back
        // now returns exactly what the toolbar Back button does.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                setResult(RESULT_CANCELED, pagesResultData())
                finish()
            }
        })

        // M-S8: restore the page order / deletions after a
        // rotation (or a background kill) instead of rebuilding
        // from the intent extras and undoing the user's work.
        val paths = savedInstanceState?.getStringArrayList("page_paths")
            ?: intent.getStringArrayListExtra(EXTRA_PAGE_PATHS)
        docName = savedInstanceState?.getString("doc_name")
            ?: intent.getStringExtra(EXTRA_DOC_NAME)
        batchEnhance = savedInstanceState?.getBoolean("batch_enhance")
            ?: intent.getBooleanExtra(EXTRA_BATCH_ENHANCE, false)
        batchEnhanced = savedInstanceState?.getBoolean("batch_enhanced", false) ?: false
        if (paths.isNullOrEmpty()) {
            Toast.makeText(this, "No pages", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        for (path in paths) {
            val file = File(path)
            if (file.exists()) pages.add(file)
        }

        adapter = PagesAdapter(
            pages,
            onOpen = { index -> openPreview(index) },
            onRotate = { index -> rotatePage(index) },
            onDelete = { index -> confirmDelete(index) }
        )
        val recycler = findViewById<RecyclerView>(R.id.pagesRecycler)
        recycler.layoutManager = GridLayoutManager(this, 2)
        recycler.adapter = adapter

        // Drag to reorder: long-press a card, drag it to its new spot.
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                if (from !in pages.indices || to !in pages.indices) return false
                Collections.swap(pages, from, to)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                // No swipe action.
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                // v0.1.358 (M14): persist reorder at once —
                // process death in Pages used to lose it
                // (draft still held the old order).
                persistPageOrder()
            }

            override fun isLongPressDragEnabled(): Boolean = true
        })
        touchHelper.attachToRecyclerView(recycler)

        updateTitle()

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnAddPage)
            .setOnClickListener {
                val data = pagesResultData()
                data.putExtra("add_page", true)
                setResult(RESULT_ADD_PAGE, data)
                finish()
            }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSavePdf)
            .setOnClickListener { saveAsPdf() }
    }

    /** v0.1.358 (M14): atomic page-order record. The
     *  scanner/book applies it on draft restore only when
     *  the page set matches exactly, then deletes it. */
    private fun persistPageOrder() {
        try {
            val target = File(filesDir, "pages_order.txt")
            val tmp = File(filesDir, "pages_order.txt.tmp")
            tmp.writeText(
                pages.joinToString("\n") { it.absolutePath }
            )
            if (!tmp.renameTo(target)) {
                target.writeText(
                    pages.joinToString("\n") { it.absolutePath }
                )
                try { tmp.delete() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateTitle() {
        val totalBytes = pages.sumOf { it.length() }
        findViewById<TextView>(R.id.tvTitle).text =
            (docName ?: "Scanned Pages") + " (${pages.size}) • ${FileUtils.formatSize(totalBytes)}"
    }

    // Tap a page and it opens full-screen (pinch to zoom,
    // double-tap to zoom in/out), so the user can read it and
    // check the scan before saving the PDF.
    private fun openPreview(index: Int) {
        if (index !in pages.indices) return
        val file = pages[index]
        val intent = Intent(this, PagePreviewActivity::class.java)
        intent.putExtra(PagePreviewActivity.EXTRA_PAGE_PATH, file.absolutePath)
        intent.putExtra(PagePreviewActivity.EXTRA_PAGE_LABEL, "Page ${index + 1}")
        startActivity(intent)
    }

    /** S-M1: delete asks FIRST. Deleting was immediate,
     *  permanent and unconfirmed — one wrong tap lost a page
     *  forever (and, with C-3, a delete the user did not mean
     *  is unrecoverable). The target file is captured at
     *  dialog time and re-resolved by identity at confirm
     *  time, so a drag-reorder in between cannot delete the
     *  wrong page. There is no undo — the dialog says so. */
    private fun confirmDelete(index: Int) {
        if (index !in pages.indices) return
        if (deleteDialog?.isShowing == true) return
        val target = pages[index]
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_discard)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.findViewById<TextView>(R.id.tvDiscardTitle).text = "Delete this page?"
        dialog.findViewById<TextView>(R.id.tvDiscardMessage).text =
            "Page ${index + 1} will be permanently deleted. This can't be undone."
        dialog.findViewById<TextView>(R.id.btnDiscardConfirm).text = "Delete"
        dialog.findViewById<View>(R.id.btnDiscardCancel).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<View>(R.id.btnDiscardConfirm).setOnClickListener {
            dialog.dismiss()
            deletePage(target)
        }
        dialog.setCancelable(true)
        dialog.setOnDismissListener { deleteDialog = null }
        deleteDialog = dialog
        dialog.show()
    }

    /** Delete [target] (resolved by file identity, not by a
     *  possibly-stale index). */
    private fun deletePage(target: File) {
        val index = pages.indexOfFirst { it.absolutePath == target.absolutePath }
        if (index < 0) return
        try {
            // L-S7: clear this page's overlays here —
            // relying on the caller leaves stale overlays
            // behind if Pages is killed by the system.
            OverlayStore.remove(pages[index].absolutePath)
            pages[index].delete()
        } catch (_: Throwable) { }
        pages.removeAt(index)
        persistPageOrder()
        if (pages.isEmpty()) {
            Toast.makeText(this, "No pages left", Toast.LENGTH_SHORT).show()
            // No pages left — tell the caller the list
            // is empty, so it drops the batch too.
            setResult(RESULT_CANCELED, pagesResultData())
            finish()
        } else {
            adapter.notifyItemRemoved(index)
            updateTitle()
        }
    }

    /** M-S6: guarded, identity-based rotate. A second tap
     *  while one rotate is running is ignored; the target is
     *  re-resolved by file path at completion, so a
     *  drag-reorder or delete mid-rotate can no longer rotate
     *  or refresh the wrong page. The rotated JPEG is written
     *  to a temp file and renamed over the original, so the
     *  adapter's thumbnail decode never reads a half-written
     *  file. S-H7: a failed rename NEVER falls back to writing
     *  directly into the original — that truncates it first,
     *  so a compress failure mid-write corrupts / loses the
     *  page. Instead the rename is retried, then tried via a
     *  second temp file; if every rename fails the original
     *  is left untouched and the rotate reports failure. */
    private fun rotatePage(index: Int) {
        if (rotateInProgress) {
            Toast.makeText(this, "Rotate already in progress", Toast.LENGTH_SHORT).show()
            return
        }
        if (index !in pages.indices) return
        val file = pages[index]
        val targetPath = file.absolutePath
        rotateInProgress = true
        Thread {
            var ok = false
            try {
                // Full-res decode is required here (unlike a
                // preview path): the rotated file IS the page,
                // so downsampling would permanently shrink it.
                // An OOM is caught below → toast, original kept.
                val bmp = BitmapFactory.decodeFile(targetPath)
                if (bmp != null) {
                    val matrix = Matrix()
                    matrix.postRotate(90f)
                    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                    val tmp = File(file.parentFile, ".rotate_${System.currentTimeMillis()}.jpg")
                    var wrote = false
                    try {
                        var compressed = false
                        tmp.outputStream().use { stream ->
                            compressed = rotated.compress(Bitmap.CompressFormat.JPEG, 95, stream)
                        }
                        if (compressed && tmp.exists() && tmp.length() > 0) {
                            wrote = tmp.renameTo(file)
                            if (!wrote) {
                                // Retry once, then via a second
                                // temp file in the same directory.
                                wrote = tmp.renameTo(file)
                                if (!wrote) {
                                    val tmp2 = File(
                                        file.parentFile,
                                        ".rotate2_${System.currentTimeMillis()}.jpg"
                                    )
                                    try {
                                        tmp.copyTo(tmp2, overwrite = true)
                                        wrote = tmp2.renameTo(file)
                                        if (!wrote) tmp2.delete()
                                    } catch (_: Throwable) {
                                        try { tmp2.delete() } catch (_: Throwable) { }
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        wrote = false
                    } finally {
                        // The temp file is never left behind;
                        // the ORIGINAL is never truncated.
                        try { tmp.delete() } catch (_: Throwable) { }
                    }
                    bmp.recycle()
                    rotated.recycle()
                    ok = wrote
                }
            } catch (_: Throwable) {
                ok = false
            }
            runOnUiThread {
                rotateInProgress = false
                if (ok) {
                    val currentIndex = pages.indexOfFirst { it.absolutePath == targetPath }
                    if (currentIndex >= 0) adapter.notifyItemChanged(currentIndex)
                } else {
                    Toast.makeText(this, "Rotate failed", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** M-S8: a rotation (or a background kill) used to undo a
     *  reorder, a delete, or a rotate — the list was rebuilt
     *  from the intent extras. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(
            "page_paths", ArrayList(pages.map { it.absolutePath })
        )
        outState.putString("doc_name", docName)
        outState.putBoolean("batch_enhance", batchEnhance)
        outState.putBoolean("batch_enhanced", batchEnhanced)
    }

    /** Save: a Batch picks its filters at the end — the
     *  Enhance screen for the first page, with "Apply to all
     *  pages" already ticked — and only then the export
     *  screen. A batch that already went through this step
     *  exports straight away. */
    private fun saveAsPdf() {
        // S-M10: a double-tap used to launch Enhance twice.
        // Cleared when the launched screen returns.
        if (saveInFlight) return
        if (pages.isEmpty()) {
            Toast.makeText(this, "No pages to save", Toast.LENGTH_SHORT).show()
            return
        }
        saveInFlight = true
        if (batchEnhance && !batchEnhanced) {
            val intent = Intent(this, EnhanceActivity::class.java)
            intent.putExtra(EnhanceActivity.EXTRA_IMAGE_PATH, pages[0].absolutePath)
            intent.putStringArrayListExtra(
                EnhanceActivity.EXTRA_PAGE_PATHS,
                ArrayList(pages.map { it.absolutePath })
            )
            intent.putExtra(EnhanceActivity.EXTRA_APPLY_ALL_CHECKED, true)
            // S-M4: the document name travels to Enhance, so
            // a name from an earlier run is kept.
            docName?.let { intent.putExtra(EnhanceActivity.EXTRA_DOC_NAME, it) }
            enhanceLauncher.launch(intent)
            return
        }
        openExport()
    }

    private fun openExport() {
        // Export opens as its OWN SCREEN (PdfExportActivity).
        val name = docName ?: "Femilaa Scan"
        val intent = Intent(this, PdfExportActivity::class.java)
        intent.putStringArrayListExtra(
            PdfExportActivity.EXTRA_PAGE_PATHS,
            ArrayList(pages.map { it.absolutePath })
        )
        intent.putExtra(PdfExportActivity.EXTRA_DOC_NAME, name)
        exportLauncher.launch(intent)
    }

    private class PagesAdapter(
        private val pages: List<File>,
        private val onOpen: (Int) -> Unit,
        private val onRotate: (Int) -> Unit,
        private val onDelete: (Int) -> Unit
    ) : RecyclerView.Adapter<PagesAdapter.PageViewHolder>() {

        class PageViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.ivPageThumb)
            val label: TextView = view.findViewById(R.id.tvPageLabel)
            val btnRotate: ImageButton = view.findViewById(R.id.btnRotate)
            val btnDelete: ImageButton = view.findViewById(R.id.btnDelete)
            /** The thumbnail currently shown by this holder, so
             *  it can be recycled when replaced (M-S4). */
            var currentThumb: Bitmap? = null
            /** Bind generation (M-S4): bumped on every bind, so
             *  a decode that finishes after a rebind — even to
             *  the same file — is recognised as stale. */
            var bindToken = 0
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_page, parent, false)
            return PageViewHolder(view)
        }

        override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
            val file = pages[position]
            holder.label.text = "Page ${position + 1}"
            // M-S4: tag the holder with this page's identity and
            // bump the bind generation — a decode that finishes
            // after a scroll/reorder rebind must never land on
            // the wrong card. The previous thumbnail is recycled
            // (after detaching it) instead of leaking per bind.
            holder.thumb.tag = file.absolutePath
            val token = ++holder.bindToken
            holder.thumb.setImageDrawable(null)
            holder.currentThumb?.let { old ->
                if (!old.isRecycled) old.recycle()
                holder.currentThumb = null
            }
            Thread {
                try {
                    val options = BitmapFactory.Options()
                    options.inSampleSize = 4
                    val bmp = BitmapFactory.decodeFile(file.absolutePath, options)
                    if (bmp == null) return@Thread
                    holder.thumb.post {
                        if (holder.bindToken != token ||
                            holder.thumb.tag != file.absolutePath
                        ) {
                            // Stale: the holder was rebound while
                            // this decode was running.
                            bmp.recycle()
                            return@post
                        }
                        holder.currentThumb?.let { old ->
                            if (old != bmp && !old.isRecycled) old.recycle()
                        }
                        holder.currentThumb = bmp
                        holder.thumb.setImageBitmap(bmp)
                    }
                } catch (_: Throwable) {
                }
            }.start()
            // Tap the card (or its thumbnail) to preview it
            // full-screen; the rotate/delete buttons keep their
            // own actions (they consume the tap first).
            holder.itemView.setOnClickListener { onOpen(holder.adapterPosition) }
            holder.thumb.setOnClickListener { onOpen(holder.adapterPosition) }
            holder.btnRotate.setOnClickListener { onRotate(holder.adapterPosition) }
            holder.btnDelete.setOnClickListener { onDelete(holder.adapterPosition) }
        }

        /** M-S4: a recycled holder drops its identity and its
         *  thumbnail, so no pending decode can resurrect it. */
        override fun onViewRecycled(holder: PageViewHolder) {
            super.onViewRecycled(holder)
            holder.thumb.tag = null
            holder.currentThumb?.let { if (!it.isRecycled) it.recycle() }
            holder.currentThumb = null
            holder.thumb.setImageDrawable(null)
        }

        override fun getItemCount(): Int = pages.size
    }
}
