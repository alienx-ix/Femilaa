package com.hakunaa.app.pdf

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentInformation
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.harmony.awt.geom.AffineTransform
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.util.Matrix
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.hakunaa.app.core.FileUtils
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * PDF tools — 100% on-device with PDFBox-Android.
 * Merge, Split, Lossless Compress, Smart Compress, Image to PDF,
 * Rotate, Watermark, Page Numbers, Delete Pages, Extract Pages,
 * Extract Images, Sign, Repair and Resize Pages are all here.
 */
object PdfTools {
    // (P-M8): Split window — at most this many part documents are
    // materialised at once. splitLength stays 1 (one page per part).
    private const val SPLIT_WINDOW_PAGES = 20
    private const val CUSTOM_TAG = "FemilaaCustom"

    /** Open state of a picked PDF (v0.1.351): Merge skips locked /
     *  unreadable files individually instead of cancelling all. */
    enum class PdfState { OK, LOCKED, INVALID }

    /** v0.1.353 (big-PDF lag fix): load with mixed memory +
     *  temp-file storage (8 MB RAM cap, temp files beside the
     *  input in the app cache) instead of PDFBox's main-memory-
     *  only default — a 390-page / 39 MB PDF then does not hold
     *  every stream in RAM or churn the GC. Falls back to the
     *  plain load if temp storage is unavailable; a locked PDF
     *  still throws InvalidPasswordException exactly as before.
     *  Same document, same results — storage only. */
    internal fun loadMixed(input: File, mb: Long = 8L): PDDocument {
        return try {
            val setting = MemoryUsageSetting.setupMixed(mb * 1024L * 1024L)
            val dir = input.parentFile
            if (dir != null) try { setting.setTempDir(dir) } catch (_: Throwable) { }
            PDDocument.load(input, setting)
        } catch (e: InvalidPasswordException) {
            throw e
        } catch (_: Throwable) {
            PDDocument.load(input) // plain fallback
        }
    }

    /** v0.1.354 (big-PDF ensure): same mixed temp-file
     *  storage for a password load (Unlock) — storage only,
     *  same document. Falls back to the plain password load;
     *  a wrong password still throws exactly as before. */
    internal fun loadMixedPassword(
        input: File, password: String
    ): PDDocument {
        return try {
            val setting = MemoryUsageSetting.setupMixed(
                8L * 1024L * 1024L
            )
            val dir = input.parentFile
            if (dir != null) {
                try { setting.setTempDir(dir) } catch (_: Throwable) { }
            }
            PDDocument.load(input, password, setting)
        } catch (e: InvalidPasswordException) {
            throw e
        } catch (_: Throwable) {
            PDDocument.load(input, password)
        }
    }

    /** v0.1.353 (big-PDF lag fix): one parsed document reused
     *  for many page-thumbnail renders. The old grid code called
     *  renderPageThumb per visible cell, and every call was a
     *  FULL PDDocument.load parse of the whole file — a dozen
     *  parallel parses of a 39 MB / 390-page PDF froze Organize,
     *  Delete and Rotate, and Sign re-parsed twice per page turn
     *  while its strip rendered all 390 pages. A session keeps
     *  at most [maxDocs] documents open (LRU, eldest closed),
     *  renders are serialised (PDFRenderer is not thread-safe,
     *  and one render at a time is what the CPU can do anyway),
     *  and close() releases everything. Callers queue only
     *  visible pages, so opening/scrolling a big PDF renders
     *  ~12 small thumbs from ONE parse. */
    class ThumbSession(private val maxDocs: Int = 3) {
        private val docs = LinkedHashMap<File, PDDocument>(16, 0.75f, true)
        @Volatile private var closed = false
        fun isClosed(): Boolean = closed

        private fun docFor(file: File): PDDocument? {
            docs[file]?.let { return it }
            val doc = try { loadMixed(file) } catch (_: Throwable) { return null }
            docs[file] = doc
            while (docs.size > maxDocs) {
                val eldest = docs.keys.firstOrNull { it != file } ?: break
                try { docs.remove(eldest)?.close() } catch (_: Throwable) { }
            }
            return doc
        }

        /** Render [pageIndex] at about [maxWidthPx] wide — same
         *  rotation-aware sizing as renderPageThumb. */
        @Synchronized
        fun render(file: File, pageIndex: Int, maxWidthPx: Int): Bitmap? {
            if (closed) return null
            return try {
                val doc = docFor(file) ?: return null
                if (pageIndex !in 0 until doc.numberOfPages) return null
                val page = doc.getPage(pageIndex)
                val box = page.mediaBox
                val rot = ((page.rotation % 360) + 360) % 360
                val pageW = if (rot == 90 || rot == 270) box.height else box.width
                if (pageW <= 0) return null
                val dpi = (72f * maxWidthPx / pageW).coerceIn(36f, 150f)
                PDFRenderer(doc).renderImageWithDPI(pageIndex, dpi)
            } catch (_: Throwable) {
                null
            }
        }

        /** pageInfo() from the already-parsed document — no
         *  extra full parse per page turn (Sign). Same
         *  cropBox/displayed-size rules as pageInfo(). */
        @Synchronized
        fun pageInfo(file: File, pageIndex: Int): Triple<Int, Float, Float>? {
            if (closed) return null
            return try {
                val doc = docFor(file) ?: return null
                val total = doc.numberOfPages
                if (pageIndex !in 0 until total) return null
                val page = doc.getPage(pageIndex)
                val box = page.cropBox
                val rot = ((page.rotation % 360) + 360) % 360
                val w = if (rot == 90 || rot == 270) box.height else box.width
                val h = if (rot == 90 || rot == 270) box.width else box.height
                Triple(total, w, h)
            } catch (_: Throwable) {
                null
            }
        }

        @Synchronized
        fun close() {
            closed = true
            for (doc in docs.values) {
                try { doc.close() } catch (_: Throwable) { }
            }
            docs.clear()
        }
    }

    fun pdfState(input: File): PdfState {
        return try {
            loadMixed(input).use { doc ->
                when {
                    doc.isEncrypted -> PdfState.LOCKED
                    doc.numberOfPages <= 0 -> PdfState.INVALID
                    else -> PdfState.OK
                }
            }
        } catch (e: InvalidPasswordException) {
            PdfState.LOCKED
        } catch (_: Throwable) {
            PdfState.INVALID
        }
    }

    /** Merge [inputs] in order into [output]. Returns true on success.
     *  v0.1.351 (40-PDF merge fix): the old code called
     *  merger.mergeDocuments(null) — null memory settings mean
     *  MAIN MEMORY ONLY in PDFBox, so merging many/large PDFs
     *  held everything in RAM and failed. Now files are appended
     *  ONE AT A TIME into a destination backed by mixed
     *  memory + temp-file storage in the cache dir, each source
     *  is closed right after its pages are appended, and no
     *  bitmaps are held. [onProgress] reports (filesDone, total)
     *  after each file; [isCancelled] is checked between files
     *  and a cancelled/failed merge deletes the partial output. */
    fun merge(
        inputs: List<File>,
        output: File,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): Boolean {
        return try {
            // v0.1.356: early storage check — a merge needs
            // roughly the inputs' total size again; fail at
            // once instead of after minutes of work.
            val needBytes = inputs.sumOf { try { it.length() } catch (_: Throwable) { 0L } }
            val freeBytes = try {
                (output.parentFile ?: output).usableSpace
            } catch (_: Throwable) { Long.MAX_VALUE }
            // v0.1.358 (M9): free==0 (disk full) used to PASS
            // the old `in 1 until` check and fail late. Require
            // the inputs' size plus a margin, 0 included.
            val needWithMargin = needBytes + needBytes / 10 + 5L * 1024 * 1024
            if (freeBytes < needWithMargin) return false
            val tempDir = output.parentFile
            fun mixed(mb: Long): MemoryUsageSetting {
                val setting = MemoryUsageSetting.setupMixed(mb * 1024L * 1024L)
                if (tempDir != null) try { setting.setTempDir(tempDir) } catch (_: Throwable) { }
                return setting
            }
            val merger = PDFMergerUtility()
            PDDocument(mixed(16)).use { dest ->
                var firstInfoSet = false
                for ((index, file) in inputs.withIndex()) {
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return false
                    }
                    PDDocument.load(file, mixed(8)).use { src ->
                        if (!firstInfoSet) {
                            try { dest.documentInformation = src.documentInformation } catch (_: Throwable) { }
                            firstInfoSet = true
                        }
                        merger.appendDocument(dest, src)
                    }
                    try { onProgress?.invoke(index + 1, inputs.size) } catch (_: Throwable) { }
                }
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return false
                }
                dest.save(output)
            }
            if (isCancelled?.invoke() == true) {
                try { output.delete() } catch (_: Throwable) { }
                return false
            }
            output.exists() && output.length() > 0L
        } catch (_: Throwable) {
            // A failed merge leaves a half-written (corrupt) output —
            // delete it so it never shows up as a result or in Cache.
            try { output.delete() } catch (_: Throwable) { }
            false
        }
    }

    /** Split [input] into one PDF per page in [outputDir]. Returns the created files.
     *  (P-M11): a failure part-way returns the parts converted so far instead of
     *  deleting them all — a 100-page split failing on page 99 yields 99 files,
     *  and the caller warns about the missing pages. */
    fun split(
        input: File, outputDir: File,
        // v0.1.358 (M1): cancel between windows/pages — a big
        // split used to run to the end even after leaving.
        isCancelled: (() -> Boolean)? = null
    ): List<File> {
        val created = mutableListOf<File>()
        try {
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                var index = 1
                // (P-M8): the old code ran Splitter.split(doc) once,
                // which materialises EVERY part PDDocument in memory
                // before a single part was saved — a large PDF could
                // OOM, and a failure in the split phase yielded zero
                // parts. Split in windows of 20 pages with the SAME
                // Splitter engine (setStartPage/setEndPage are
                // 1-based inclusive — verified against the
                // pdfbox-android 2.0.27 bytecode): each window's
                // parts are saved + closed at once, so at most one
                // window is ever in memory and a failure still
                // keeps every part saved so far (P-M11).
                var start = 1
                while (start <= total) {
                    if (isCancelled?.invoke() == true) return created
                    val end = minOf(start + SPLIT_WINDOW_PAGES - 1, total)
                    val splitter = com.tom_roush.pdfbox.multipdf.Splitter()
                    // (v0.1.277 build fix): explicit setter calls —
                    // Splitter has setStartPage/setEndPage but NO
                    // getters, so Kotlin property syntax
                    // (splitter.startPage = …) does not resolve and
                    // fails with "cannot access: it is private".
                    splitter.setStartPage(start)
                    splitter.setEndPage(end)
                    splitter.setSplitAtPage(1)
                    val parts = splitter.split(doc)
                    for (part in parts) {
                        if (isCancelled?.invoke() == true) {
                            try { part.close() } catch (_: Throwable) { }
                            continue
                        }
                        val out = File(outputDir, "femilaa_page_$index.pdf")
                        try {
                            part.use { it.save(out) }
                            created.add(out)
                        } catch (e: Throwable) {
                            // A part that failed to save must not
                            // linger as a partial file — and the
                            // failure aborts the split (as before),
                            // keeping only the parts saved so far.
                            try { out.delete() } catch (_: Throwable) { }
                            throw e
                        }
                        index++
                    }
                    start = end + 1
                }
            }
        } catch (_: Throwable) {
            // (P-M11): keep the parts converted so far — deleting
            // them all made one bad page cost the whole split.
            // The caller warns that the split is partial.
            return created
        }
        return created
    }

    /**
     * Lossless Compress (v0.1.151): REAL lossless compression.
     * The old version only stripped metadata and re-saved — most
     * real PDFs are already saved with compressed streams, so it
     * reported "Already optimized" for every file. This version
     * Flate-compresses every stream that is stored UNCOMPRESSED
     * (no filter at all — usually page content streams and other
     * raw data), strips the metadata, and rebuilds the file.
     * Streams that already have a filter are NEVER touched — JPEG
     * images (DCTDecode), Flate streams and font data stay exactly
     * as they are, so quality is 100% the same. Returns the bytes
     * saved, 0 if the PDF truly cannot shrink losslessly (in that
     * case NO output file is left behind), or -1 on failure.
     */
    fun compressLossless(
        input: File,
        output: File,
        // v0.1.350: optional cancel check (between streams and
        // before save). Null = old behaviour exactly. Returns
        // -2 when cancelled, with no output left behind.
        isCancelled: (() -> Boolean)? = null
    ): Long {
        return try {
            loadMixed(input).use { doc ->
                doc.documentInformation = PDDocumentInformation()
                // Flate-compress unfiltered streams. A stream with
                // no filter holds raw bytes; wrapping them in
                // FlateDecode is exactly what a "fully compressed"
                // save does, and PDFBox decodes them identically
                // on read — so this is lossless by construction.
                // The raw bytes are read BEFORE the filter is set:
                // reading after would try to inflate raw data.
                for (cosObj in doc.document.objects) {
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return -2L
                    }
                    val base = try { cosObj.getObject() } catch (_: Throwable) { null } ?: continue
                    if (base !is COSStream) continue
                    try {
                        if (base.filters != null) continue
                        val raw = base.unfilteredStream
                        val out = base.createOutputStream(COSName.FLATE_DECODE)
                        raw.use { inputStream ->
                            out.use { outputStream ->
                                val buf = ByteArray(8192)
                                var n: Int
                                while (inputStream.read(buf).also { n = it } >= 0) {
                                    outputStream.write(buf, 0, n)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // One bad stream must never kill the file.
                    }
                }
                // Deduplicate identical images (v0.1.193): the same
                // image embedded twice (a duplicated page, a repeated
                // logo) is stored twice. Share one copy — a real
                // lossless saving. The orphaned stream is dropped by
                // PDFBox on save (it never writes unreferenced
                // objects). Verified by JVM test: same JPEG on 2
                // pages, 41246 -> 21119 bytes, PDF still valid.
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return -2L
                }
                deduplicateImages(doc)
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return -2L
                }
                doc.save(output)
            }
            if (isCancelled?.invoke() == true) {
                try { output.delete() } catch (_: Throwable) { }
                return -2L
            }
            val saved = input.length() - output.length()
            if (saved <= 0) {
                // Truly already optimized (or re-save overhead made
                // it bigger): never hand back a larger file.
                try { output.delete() } catch (_: Throwable) { }
                0L
            } else {
                saved
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    /**
     * Replace every duplicate image XObject (identical bytes) with a
     * reference to the first copy. Returns how many references were
     * replaced. A page that referenced the duplicate now references
     * the shared copy; the orphaned stream is dropped on save.
     * Best-effort: any failure leaves the document untouched.
     */
    private fun deduplicateImages(doc: PDDocument): Int {
        var replaced = 0
        try {
            val seen = HashMap<String, COSStream>()
            for (page in doc.pages) {
                val res = try { page.resources } catch (_: Throwable) { null } ?: continue
                val xobjects = try {
                    res.cosObject.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
                } catch (_: Throwable) {
                    null
                } ?: continue
                for (name in xobjects.keySet().toList()) {
                    try {
                        val base = xobjects.getDictionaryObject(name) ?: continue
                        if (base !is COSStream) continue
                        if (base.getNameAsString(COSName.SUBTYPE) != "Image") continue
                        val key = imageIdentityKey(base) ?: continue
                        val first = seen[key]
                        if (first == null) {
                            seen[key] = base
                        } else if (first !== base) {
                            xobjects.setItem(name, first)
                            replaced++
                        }
                    } catch (_: Throwable) {
                        // One bad XObject must never kill the file.
                    }
                }
            }
        } catch (_: Throwable) {
            // Dedup is best-effort; the Flate pass already ran.
        }
        return replaced
    }

    /** Identity of an image: every rendering-relevant dictionary
     *  entry (dimensions, colour space incl. ICC profile bytes,
     *  Decode array, ImageMask, SMask / Mask transparency, intent,
     *  interpolation, filter + decode parms) plus SHA-256 of the
     *  decoded image bytes. Two images merge only when ALL of
     *  that matches — identical pixels with different transparency
     *  or colour handling must never share one copy. Null (skip
     *  dedup) on any failure or external-file stream. */
    private fun imageIdentityKey(stream: COSStream): String? {
        return try {
            // External-file streams (/F) hold no bytes here; never
            // guess their identity.
            if (stream.getDictionaryObject("F") != null) return null
            val sb = StringBuilder()
            // Full names and the inline-image abbreviations both
            // occur in real files (/Width or /W, /ColorSpace or
            // /CS, ...), so read each entry under either name.
            val entries = listOf(
                "Width" to "W", "Height" to "H",
                "BitsPerComponent" to "BPC", "ColorSpace" to "CS",
                "Decode" to "D", "ImageMask" to "IM",
                "SMask" to "SMask", "Mask" to "Mask",
                "Intent" to "Intent", "Interpolate" to "I",
                "Filter" to "Filter", "DecodeParms" to "DP",
                "Alternates" to "Alternates"
            )
            for ((full, abbrev) in entries) {
                val value = stream.getDictionaryObject(full)
                    ?: stream.getDictionaryObject(abbrev)
                sb.append(full).append('=')
                sb.append(cosIdentity(value, 0) ?: return null)
                sb.append('|')
            }
            // Hash the decoded bytes in 8 KB chunks — never load
            // the image's full bytes just to hash them.
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var rawSize = 0L
            stream.createInputStream().use { inp ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                    rawSize += n
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            sb.append(rawSize).append('|').append(hex)
            sb.toString()
        } catch (_: Throwable) {
            null
        }
    }

    /** Canonical text identity of a COS value, recursing into
     *  arrays, dictionaries and streams (an SMask / Mask / ICC
     *  profile stream contributes its own dictionary entries and
     *  a hash of its decoded bytes). Null when too deep or
     *  unreadable — the caller then skips dedup for that image,
     *  which is always safe. Dictionary entries that do not
     *  affect rendering (Length, Metadata, StructParents, OC,
     *  PieceInfo, ...) are excluded so true duplicates with
     *  different bookkeeping still merge; every other entry is
     *  included, so an unrecognised rendering key can only ever
     *  prevent a merge, never cause a wrong one. */
    private fun cosIdentity(
        value: com.tom_roush.pdfbox.cos.COSBase?,
        depth: Int
    ): String? {
        if (value == null) return "-"
        if (depth > 6) return null
        return try {
            when (value) {
                is com.tom_roush.pdfbox.cos.COSObject ->
                    cosIdentity(value.getObject(), depth + 1)
                is COSStream -> {
                    if (value.getDictionaryObject("F") != null) return null
                    val sb = StringBuilder("stream{")
                    val skip = setOf(
                        "Length", "Length1", "Metadata", "StructParent",
                        "StructParents", "OC", "PieceInfo", "ID",
                        "LastModified", "Name"
                    )
                    for (name in value.keySet().sortedBy { it.getName() }) {
                        if (name.getName() in skip) continue
                        sb.append(name.getName()).append('=')
                        sb.append(
                            cosIdentity(value.getDictionaryObject(name), depth + 1)
                                ?: return null
                        )
                        sb.append(';')
                    }
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    value.createInputStream().use { inp ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            digest.update(buf, 0, n)
                            size += n
                        }
                    }
                    val hex = digest.digest()
                        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                    sb.append("bytes=").append(size).append(':').append(hex)
                    sb.append('}')
                    sb.toString()
                }
                is COSDictionary -> {
                    val sb = StringBuilder("dict{")
                    for (name in value.keySet().sortedBy { it.getName() }) {
                        sb.append(name.getName()).append('=')
                        sb.append(
                            cosIdentity(value.getDictionaryObject(name), depth + 1)
                                ?: return null
                        )
                        sb.append(';')
                    }
                    sb.append('}')
                    sb.toString()
                }
                is com.tom_roush.pdfbox.cos.COSArray -> {
                    val sb = StringBuilder("array[")
                    for (item in value) {
                        sb.append(cosIdentity(item, depth + 1) ?: return null)
                        sb.append(';')
                    }
                    sb.append(']')
                    sb.toString()
                }
                else -> value.javaClass.simpleName + ":" + value.toString()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Smart Compress (lossy): downscale every embedded image that is
     * larger than [targetDpi] at full-page size, re-encode as JPEG
     * [jpegQuality]. Also re-encodes large images even when they fit
     * the page — INCLUDING images already stored as JPEG (a JPEG
     * saved at quality 95–100 shrinks 30–50% at JPEG 82%; the old
     * code skipped those, so Smart reported "already optimized" on
     * the most common PDFs). Per image, JPEG and lossless (Flate)
     * are both measured and the smaller is kept — screenshots and
     * line art compress far better lossless, photos far better as
     * JPEG. Typical result 60–70% smaller, eye cannot tell at
     * 150 DPI. Also strips metadata.
     * Returns the number of images replaced, or -1 on failure.
     * NOTE: this can make a file BIGGER if the original images were
     * already low-quality JPEGs (re-encoding at 82% grows them).
     * Use [compressSmartBest] for the safe version that never hands
     * back a bigger file.
     */
    fun compressSmart(
        input: File,
        output: File,
        targetDpi: Int = 150,
        jpegQuality: Float = 0.82f,
        // v0.1.350: real page progress (page, totalPages) and an
        // optional cancel check between pages/images and before
        // save. Null = old behaviour exactly; the compression
        // algorithm/params are untouched. Returns -2 when
        // cancelled, with no output left behind.
        onPage: ((page: Int, totalPages: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): Int {
        var replaced = 0
        // v0.1.356 (H8): one image cache for the whole run — a
        // logo/header repeated on every page of a 390-page PDF
        // was decoded + re-encoded (JPEG and lossless both) on
        // EVERY page. Same targetDpi/quality/max-size images now
        // reuse the first replacement; encode params and quality
        // are unchanged. A fresh cache per call, so different
        // Smart levels / Custom runs never share replacements.
        val imageCache = SmartImageCache()
        return try {
            loadMixed(input).use { doc ->
                val totalPages = doc.numberOfPages
                var pageIndex = 0
                for (page in doc.pages) {
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return -2
                    }
                    pageIndex++
                    try { onPage?.invoke(pageIndex, totalPages) } catch (_: Throwable) { }
                    val maxW = (page.mediaBox.width / 72f * targetDpi).toInt()
                    val maxH = (page.mediaBox.height / 72f * targetDpi).toInt()
                    replaced += downscaleImages(
                        doc, page.resources, maxW, maxH, jpegQuality,
                        isCancelled = isCancelled, cache = imageCache
                    )
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return -2
                    }
                }
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return -2
                }
                doc.documentInformation = PDDocumentInformation()
                doc.save(output)
            }
            if (isCancelled?.invoke() == true) {
                try { output.delete() } catch (_: Throwable) { }
                return -2
            }
            replaced
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * Merge-result compression ONLY (v0.1.351, user-approved
     * "best" for this place; Smart Compress / Lossless / image /
     * video algorithms are untouched). The old Merge variants
     * reused compressSmart, which (a) sized images against the
     * FULL page, so an image shown at half page kept twice the
     * pixels its label promised, (b) replaced an image even when
     * the new stream was BIGGER than the original, and (c) never
     * deduplicated the repeated images/fonts a merge creates —
     * a 1.7 MB merge came back 1.6 MB (4%) at 150 DPI/JPEG 82%.
     * This version:
     *  - measures each image's DISPLAYED size from the content
     *    stream (cm/Do, nested forms included) and downsamples
     *    to [targetDpi] at that size — text stays vector;
     *  - keeps a replacement ONLY when its stream is actually
     *    smaller than the original image stream;
     *  - deduplicates identical images before and after, reuses
     *    one replacement for every use of the same image;
     *  - Flate-compresses unfiltered streams, strips metadata
     *    and page thumbnails;
     *  - skips transparency-masked / image-mask / CMYK images
     *    rather than risk changing how they render.
     * Returns images replaced, -2 cancelled (no output left),
     * -1 failure. Caller still drops any output not smaller
     * than the merged original.
     */
    fun compressForMergeResult(
        input: File,
        output: File,
        targetDpi: Int,
        jpegQuality: Float,
        onPage: ((page: Int, totalPages: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): Int {
        var replaced = 0
        return try {
            val setting = MemoryUsageSetting.setupMixed(16L * 1024L * 1024L)
            output.parentFile?.let { dir ->
                try { setting.setTempDir(dir) } catch (_: Throwable) { }
            }
            PDDocument.load(input, setting).use { doc ->
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return -2
                }
                deduplicateImages(doc)
                // Displayed size (points) per image stream.
                val displayed = java.util.IdentityHashMap<COSStream, FloatArray>()
                val totalPages = doc.numberOfPages
                var pageIndex = 0
                for (page in doc.pages) {
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return -2
                    }
                    pageIndex++
                    try { onPage?.invoke(pageIndex, totalPages) } catch (_: Throwable) { }
                    try {
                        collectDisplayedSizes(
                            page, page.resources,
                            floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
                            displayed, 0,
                            java.util.Collections.newSetFromMap(
                                java.util.IdentityHashMap<COSDictionary, Boolean>()
                            )
                        )
                    } catch (_: Throwable) {
                        // Displayed-size scan is best-effort; the
                        // page-size fallback below still applies.
                    }
                }
                // One replacement per original image stream.
                val replacements =
                    java.util.IdentityHashMap<COSStream, PDImageXObject?>()
                val visitedResources = java.util.Collections.newSetFromMap(
                    java.util.IdentityHashMap<COSDictionary, Boolean>()
                )
                pageIndex = 0
                for (page in doc.pages) {
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return -2
                    }
                    pageIndex++
                    try { onPage?.invoke(pageIndex, totalPages) } catch (_: Throwable) { }
                    replaced += recompressMergeImages(
                        doc, page.resources,
                        page.mediaBox.width, page.mediaBox.height,
                        targetDpi, jpegQuality, displayed,
                        replacements, visitedResources, isCancelled
                    )
                }
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return -2
                }
                deduplicateImages(doc)
                // Flate-compress streams stored uncompressed.
                for (cosObj in doc.document.objects) {
                    if (isCancelled?.invoke() == true) {
                        try { output.delete() } catch (_: Throwable) { }
                        return -2
                    }
                    val base = try { cosObj.getObject() } catch (_: Throwable) { null }
                        ?: continue
                    if (base !is COSStream) continue
                    try {
                        if (base.filters != null) continue
                        val raw = base.unfilteredStream
                        val out = base.createOutputStream(COSName.FLATE_DECODE)
                        raw.use { inp ->
                            out.use { outStream ->
                                val buf = ByteArray(8192)
                                var n: Int
                                while (inp.read(buf).also { n = it } >= 0) {
                                    outStream.write(buf, 0, n)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // One bad stream must never kill the file.
                    }
                }
                try { doc.documentInformation = PDDocumentInformation() } catch (_: Throwable) { }
                try { doc.documentCatalog.setMetadata(null) } catch (_: Throwable) { }
                for (page in doc.pages) {
                    try { page.cosObject.removeItem(COSName.THUMB) } catch (_: Throwable) { }
                }
                if (isCancelled?.invoke() == true) {
                    try { output.delete() } catch (_: Throwable) { }
                    return -2
                }
                doc.save(output)
            }
            if (isCancelled?.invoke() == true) {
                try { output.delete() } catch (_: Throwable) { }
                return -2
            }
            replaced
        } catch (_: Throwable) {
            try { output.delete() } catch (_: Throwable) { }
            -1
        }
    }

    /** Compose matrices: apply [m] first, then [ctm].
     *  Matrix form [a b c d e f]: x' = a*x + c*y + e,
     *  y' = b*x + d*y + f. */
    private fun concatMatrix(m: FloatArray, ctm: FloatArray): FloatArray =
        floatArrayOf(
            ctm[0] * m[0] + ctm[2] * m[1],
            ctm[1] * m[0] + ctm[3] * m[1],
            ctm[0] * m[2] + ctm[2] * m[3],
            ctm[1] * m[2] + ctm[3] * m[3],
            ctm[0] * m[4] + ctm[2] * m[5] + ctm[4],
            ctm[1] * m[4] + ctm[3] * m[5] + ctm[5]
        )

    /** Scan a content stream for image Do operators and record
     *  the largest displayed size (points) of each image. */
    private fun collectDisplayedSizes(
        content: com.tom_roush.pdfbox.contentstream.PDContentStream,
        resources: PDResources?,
        baseCtm: FloatArray,
        displayed: java.util.IdentityHashMap<COSStream, FloatArray>,
        depth: Int,
        visitedForms: MutableSet<COSDictionary>
    ) {
        if (resources == null || depth > 8) return
        val parser = com.tom_roush.pdfbox.pdfparser.PDFStreamParser(content)
        parser.parse()
        val tokens = parser.tokens ?: return
        var ctm = baseCtm
        val stack = mutableListOf<FloatArray>()
        val operands = mutableListOf<Any?>()
        for (token in tokens) {
            if (token is com.tom_roush.pdfbox.contentstream.operator.Operator) {
                when (token.name) {
                    "q" -> stack.add(ctm.copyOf())
                    "Q" -> if (stack.isNotEmpty()) ctm = stack.removeAt(stack.size - 1)
                    "cm" -> {
                        val nums = operands.filterIsInstance<
                            com.tom_roush.pdfbox.cos.COSNumber>()
                        if (nums.size >= 6) {
                            val m = FloatArray(6) { nums[it].floatValue() }
                            ctm = concatMatrix(m, ctm)
                        }
                    }
                    "Do" -> {
                        val name = operands.filterIsInstance<COSName>()
                            .firstOrNull()
                        if (name != null) {
                            val xObject = try {
                                resources.getXObject(name)
                            } catch (_: Throwable) { null }
                            when (xObject) {
                                is PDImageXObject -> {
                                    val w = kotlin.math.sqrt(
                                        ctm[0] * ctm[0] + ctm[1] * ctm[1]
                                    )
                                    val h = kotlin.math.sqrt(
                                        ctm[2] * ctm[2] + ctm[3] * ctm[3]
                                    )
                                    if (w > 0f && h > 0f) {
                                        val key = xObject.cosObject
                                        val old = displayed[key]
                                        if (old == null) {
                                            displayed[key] = floatArrayOf(w, h)
                                        } else {
                                            if (w > old[0]) old[0] = w
                                            if (h > old[1]) old[1] = h
                                        }
                                    }
                                }
                                is PDFormXObject -> {
                                    if (visitedForms.add(xObject.cosObject)) {
                                        val fm = try {
                                            xObject.matrix
                                        } catch (_: Throwable) { null }
                                        val formMatrix = if (fm != null) {
                                            floatArrayOf(
                                                fm.scaleX, fm.shearY,
                                                fm.shearX, fm.scaleY,
                                                fm.translateX, fm.translateY
                                            )
                                        } else {
                                            floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
                                        }
                                        try {
                                            collectDisplayedSizes(
                                                xObject, xObject.resources,
                                                concatMatrix(formMatrix, ctm),
                                                displayed, depth + 1,
                                                visitedForms
                                            )
                                        } catch (_: Throwable) { }
                                        visitedForms.remove(xObject.cosObject)
                                    }
                                }
                                else -> { }
                            }
                        }
                    }
                }
                operands.clear()
            } else {
                operands.add(token)
            }
        }
    }

    /** Recompress images in [resources] for a Merge result.
     *  Returns how many image references were replaced. */
    private fun recompressMergeImages(
        doc: PDDocument,
        resources: PDResources?,
        pageW: Float,
        pageH: Float,
        targetDpi: Int,
        quality: Float,
        displayed: java.util.IdentityHashMap<COSStream, FloatArray>,
        replacements: java.util.IdentityHashMap<COSStream, PDImageXObject?>,
        visitedResources: MutableSet<COSDictionary>,
        isCancelled: (() -> Boolean)?
    ): Int {
        if (resources == null) return 0
        if (!visitedResources.add(resources.cosObject)) return 0
        var count = 0
        val names = resources.xObjectNames?.toList() ?: return 0
        for (name in names) {
            if (isCancelled?.invoke() == true) return count
            val xObject = try {
                resources.getXObject(name)
            } catch (_: Throwable) { continue } ?: continue
            when (xObject) {
                is PDImageXObject -> {
                    val key = xObject.cosObject
                    val replacement = if (replacements.containsKey(key)) {
                        replacements[key]
                    } else {
                        val made = recompressMergeImage(
                            doc, xObject, pageW, pageH,
                            targetDpi, quality, displayed[key]
                        )
                        replacements[key] = made
                        made
                    }
                    if (replacement != null) {
                        resources.put(name, replacement)
                        count++
                    }
                }
                is PDFormXObject -> count += recompressMergeImages(
                    doc, xObject.resources, pageW, pageH,
                    targetDpi, quality, displayed,
                    replacements, visitedResources, isCancelled
                )
            }
        }
        return count
    }

    /** One image for a Merge result: downsample to [targetDpi]
     *  at its displayed size and keep the new stream only when
     *  it is genuinely smaller than the original stream. */
    private fun recompressMergeImage(
        doc: PDDocument,
        image: PDImageXObject,
        pageW: Float,
        pageH: Float,
        targetDpi: Int,
        quality: Float,
        displayedPts: FloatArray?
    ): PDImageXObject? {
        return try {
            // Never risk rendering changes: transparency masks,
            // 1-bit image masks and CMYK images stay as they are.
            val dict = image.cosObject
            if (dict.getDictionaryObject(COSName.SMASK) != null) return null
            if (dict.getDictionaryObject("Mask") != null) return null
            if (image.isStencil) return null
            val csName = try {
                image.colorSpace?.name ?: ""
            } catch (_: Throwable) { "" }
            if (csName.contains("CMYK", ignoreCase = true)) return null
            val dispW = displayedPts?.get(0) ?: pageW
            val dispH = displayedPts?.get(1) ?: pageH
            val maxW = (dispW / 72f * targetDpi).toInt().coerceAtLeast(1)
            val maxH = (dispH / 72f * targetDpi).toInt().coerceAtLeast(1)
            val needsDownscale = image.width > maxW || image.height > maxH
            val pixelCount = image.width.toLong() * image.height.toLong()
            if (!needsDownscale && pixelCount <= 50_000L) return null
            val originalLength = try { dict.getLength() } catch (_: Throwable) { -1L }
            val bitmap = image.image ?: return null
            try {
                val scaled = if (needsDownscale) {
                    val scale = minOf(
                        maxW / bitmap.width.toFloat(),
                        maxH / bitmap.height.toFloat()
                    ).coerceAtMost(1f)
                    Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    bitmap
                }
                val flat = flattenOnWhite(scaled)
                val jpeg = try {
                    JPEGFactory.createFromImage(doc, flat, quality)
                } catch (_: Throwable) { null }
                var result = jpeg
                val scaledPixels = flat.width.toLong() * flat.height.toLong()
                if (!flat.hasAlpha() && scaledPixels <= 3_000_000L) {
                    val lossless = try {
                        LosslessFactory.createFromImage(doc, flat)
                    } catch (_: Throwable) { null }
                    if (lossless != null) {
                        if (jpeg == null) {
                            result = lossless
                        } else {
                            val jpegSize = try {
                                jpeg.getCOSStream().getLength()
                            } catch (_: Throwable) { -1L }
                            val losslessSize = try {
                                lossless.getCOSStream().getLength()
                            } catch (_: Throwable) { -1L }
                            if (losslessSize > 0 &&
                                (jpegSize <= 0 || losslessSize < jpegSize)
                            ) {
                                try { jpeg.getCOSStream().close() } catch (_: Throwable) { }
                                result = lossless
                            } else {
                                try { lossless.getCOSStream().close() } catch (_: Throwable) { }
                            }
                        }
                    }
                }
                if (flat !== scaled) flat.recycle()
                if (scaled !== bitmap) scaled.recycle()
                // Keep only a genuinely smaller stream. A
                // same-size re-encode must save at least ~8% to
                // be worth any quality change; a downscale must
                // still be smaller than the original stream.
                val newLength = try {
                    result?.getCOSStream()?.getLength() ?: -1L
                } catch (_: Throwable) { -1L }
                val keep = result != null && originalLength > 0 &&
                    newLength > 0 && if (needsDownscale) {
                        newLength < originalLength
                    } else {
                        newLength * 100 < originalLength * 92
                    }
                if (!keep) {
                    try { result?.getCOSStream()?.close() } catch (_: Throwable) { }
                    return null
                }
                result
            } finally {
                try { bitmap.recycle() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Best Smart Compress: try EVERY setting level — 150 DPI / JPEG
     * 82%, 100 DPI / JPEG 70%, 72 DPI / JPEG 60%, 72 DPI / JPEG
     * 50% — and keep the SMALLEST output, not just the first one
     * that is smaller. The earlier version stopped at the first
     * smaller result, so a 3.7 MB PDF came back only 14% smaller
     * (100 DPI / 70%) when the stronger settings would have shrunk
     * it much more. Best means best: the app tries them all and
     * hands back the smallest file. A Smart Compress never hands
     * back a bigger file.
     * Returns a Pair: (images replaced, settings note). The note is
     * "" if the standard settings won, or names the stronger
     * settings used. Returns (0, "already") if even the strongest
     * settings could not shrink it (in that case NO output file is
     * left behind). Returns NULL when the best result could not be
     * moved to [output] (P-M3) — a success-shaped result with no
     * file at [output] is a lie; callers must treat null as a
     * failed save, not as "already as small as it gets".
     */
    fun compressSmartBest(input: File, output: File): Pair<Int, String>? {
        val inputSize = input.length()
        val attempts = listOf(
            Triple(150, 0.82f, ""),
            Triple(100, 0.70f, " (used 100 DPI, JPEG 70%)"),
            Triple(72, 0.60f, " (used 72 DPI, JPEG 60%)"),
            Triple(72, 0.50f, " (used 72 DPI, JPEG 50%)")
        )
        var bestReplaced = -1
        var bestNote = ""
        var bestSize = Long.MAX_VALUE
        // Best candidate whose rename/copy to [output] failed —
        // kept on disk (never deleted) until a smaller one
        // replaces it (v0.1.260, audit M-P13).
        var keptCandidate: File? = null
        // Try every level and keep the smallest output.
        for ((dpi, quality, note) in attempts) {
            val candidate = File(
                output.parent,
                "${output.nameWithoutExtension}_try${dpi}_${(quality * 100).toInt()}.pdf"
            )
            val replaced = compressSmart(input, candidate, dpi, quality)
            if (replaced < 0 || !candidate.exists()) {
                try { candidate.delete() } catch (_: Throwable) { }
                continue
            }
            val size = candidate.length()
            if (size < inputSize && size < bestSize) {
                // This is the smallest so far — keep it, drop the old best.
                try { output.delete() } catch (_: Throwable) { }
                val renamed = try { candidate.renameTo(output) } catch (_: Throwable) { false }
                var haveOutput = renamed && output.exists() && output.length() == size
                if (!haveOutput) {
                    // renameTo can fail (e.g. across filesystems) —
                    // fall back to a stream copy instead of losing
                    // the best result (v0.1.260, audit M-P13, L-W11).
                    haveOutput = try {
                        candidate.inputStream().use { inp ->
                            FileOutputStream(output).use { out -> inp.copyTo(out) }
                        }
                        output.exists() && output.length() == size
                    } catch (_: Throwable) {
                        false
                    }
                }
                if (haveOutput) {
                    // A previously kept candidate is superseded.
                    keptCandidate?.let { old ->
                        if (old != candidate) try { old.delete() } catch (_: Throwable) { }
                    }
                    keptCandidate = null
                    try { candidate.delete() } catch (_: Throwable) { }
                    bestReplaced = replaced
                    bestNote = note
                    bestSize = output.length()
                } else {
                    // Both rename and copy failed — KEEP the
                    // candidate file (do NOT delete it) and do NOT
                    // claim "already": a smaller result exists, it
                    // just could not be moved to [output]. It stays
                    // at its _try path until the cache expires.
                    keptCandidate?.let { old ->
                        if (old != candidate) try { old.delete() } catch (_: Throwable) { }
                    }
                    keptCandidate = candidate
                    bestReplaced = replaced
                    bestNote = note
                    bestSize = size
                }
            } else {
                try { candidate.delete() } catch (_: Throwable) { }
            }
        }
        return when {
            bestReplaced < 0 -> {
                try { output.delete() } catch (_: Throwable) { }
                Pair(0, "already")
            }
            keptCandidate != null -> {
                // (P-M3): the smallest result exists, but rename +
                // copy both failed — there is NO file at [output].
                // Report failure (null), never a success-shaped
                // Pair. A partial copy at [output] must not linger.
                try { output.delete() } catch (_: Throwable) { }
                // (L-5): the kept candidate used to stay at its
                // _try path, invisible in pdf/ until expiry, with
                // NO reference to it ever escaping this function
                // (null is returned and the path is not exposed) —
                // delete it instead of stranding it.
                try { keptCandidate.delete() } catch (_: Throwable) { }
                null
            }
            else -> Pair(bestReplaced, bestNote)
        }
    }

    /** One Smart Compress level result (v0.1.149). */
    data class SmartLevel(
        val dpi: Int,
        val quality: Float,
        val label: String,
        val file: File,
        val size: Long,
        val replaced: Int
    )

    /**
     * Smart Compress — ADAPTIVE levels (user-approved design,
     * 2026-12-08): ladder 200 DPI / JPEG 90%, 150 DPI / JPEG
     * 82%, 100 DPI / JPEG 70%, 72 DPI / JPEG 60%, 72 DPI /
     * JPEG 50%, then stronger 72 DPI / JPEG 40%, 30%, 20%
     * (the Custom-target ladder tail).
     *
     * A row is USEFUL only if it saves at least 5% versus the
     * original (and has a distinct size). Levels are generated
     * down the ladder until 5 useful rows exist or the ladder
     * is exhausted; only useful rows are returned (best
     * quality first, never more than 5, so the no-scroll
     * results screen always fits) and every non-useful
     * candidate file is deleted and never shown. This kills
     * the useless top row on already-compressed PDFs (e.g.
     * input already at 150 DPI / JPEG 82%: that level saves
     * <1% and used to parade at the top — now it is skipped
     * and a stronger level fills the 5th row instead).
     * Stronger levels are generated ONLY when needed to fill
     * (no wasted time/battery when all 5 standard levels are
     * already useful). Fewer than 5 rows only when the whole
     * ladder is exhausted. If NO level saves 5% or more —
     * even if a tiny 1-4% shrink exists — the result is the
     * honest Already optimized state (empty list): a <5%
     * saving is not a useful Smart result. (This supersedes
     * the earlier <1% threshold.)
     */
    fun compressSmartLevels(
        input: File,
        outDir: File,
        onLevelDone: ((done: Int, total: Int) -> Unit)? = null,
        // v0.1.350: real page progress within the running level
        // plus overall percent, and cancel between pages/levels.
        // On cancel every candidate temp is deleted and an empty
        // list returns (caller distinguishes via its own flag).
        onProgress: ((page: Int, totalPages: Int, percent: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): List<SmartLevel> {
        val standard = listOf(
            Triple(200, 0.90f, "200 DPI • JPEG 90%"),
            Triple(150, 0.82f, "150 DPI • JPEG 82%"),
            Triple(100, 0.70f, "100 DPI • JPEG 70%"),
            Triple(72, 0.60f, "72 DPI • JPEG 60%"),
            Triple(72, 0.50f, "72 DPI • JPEG 50%")
        )
        val stronger = listOf(
            Triple(72, 0.40f, "72 DPI • JPEG 40%"),
            Triple(72, 0.30f, "72 DPI • JPEG 30%"),
            Triple(72, 0.20f, "72 DPI • JPEG 20%")
        )
        val inputSize = input.length()
        val generated = mutableListOf<SmartLevel>()
        var done = 0
        // Progress total grows from 5 to 8 only if the adaptive
        // stronger levels are needed; the caller resizes its
        // progress bar from the reported total.
        var total = standard.size
        fun generateOne(level: Triple<Int, Float, String>) {
            val (dpi, quality, label) = level
            val candidate = File(outDir, "smart_${dpi}_${(quality * 100).toInt()}.pdf")
            val replaced = compressSmart(
                input, candidate, dpi, quality,
                onPage = { page, totalPages ->
                    val pageFrac = if (totalPages > 0) {
                        page.toFloat() / totalPages
                    } else 0f
                    val percent = (((done + pageFrac) / total) * 100)
                        .toInt().coerceIn(0, 99)
                    try { onProgress?.invoke(page, totalPages, percent) }
                    catch (_: Throwable) { }
                },
                isCancelled = isCancelled
            )
            if (replaced < 0 || !candidate.exists() || candidate.length() <= 0L) {
                try { candidate.delete() } catch (_: Throwable) { }
            } else {
                generated.add(
                    SmartLevel(dpi, quality, label, candidate, candidate.length(), replaced)
                )
            }
            done++
            onLevelDone?.invoke(done, total)
        }
        // Useful rows = saving at least 5% versus the original
        // AND distinct size (duplicate sizes collapse to the
        // best-quality level below, so they must not count
        // toward the 5). Exact boundary: size*100 <= input*95
        // means exactly-5% saving qualifies, with no integer-
        // truncation drift.
        fun isUseful(size: Long): Boolean = size * 100 <= inputSize * 95
        fun usefulCount(): Int {
            val sizes = HashSet<Long>()
            for (level in generated) {
                if (isUseful(level.size)) sizes.add(level.size)
            }
            return sizes.size
        }
        for (level in standard) {
            if (isCancelled?.invoke() == true) break
            generateOne(level)
        }
        // Fill up to 5 useful rows with stronger levels, one at
        // a time, stopping as soon as 5 exist. (Earlier rules
        // first extended only below 3 smaller levels — always
        // exactly 4 results — then filled to 5 smaller rows,
        // which paraded a useless <1% top row on already-
        // compressed PDFs. Now the fill target is 5 USEFUL
        // rows, so weak top levels are skipped and replaced.)
        if (usefulCount() < standard.size) {
            total = standard.size + stronger.size
            for (level in stronger) {
                if (isCancelled?.invoke() == true) break
                if (usefulCount() >= standard.size) break
                generateOne(level)
            }
        }
        if (isCancelled?.invoke() == true) {
            // Cancelled: no result, no temp candidates left.
            for (level in generated) {
                try { level.file.delete() } catch (_: Throwable) { }
            }
            return emptyList()
        }
        // Show only useful levels: delete every non-useful
        // candidate (not smaller, or saving under 5%) so it can
        // never be displayed, selected, saved, or cached.
        // Duplicate sizes collapse to the best-quality level
        // (text-only / tiny-image PDFs produce identical copies
        // at every level — five identical rows would be a fake
        // result). If no level saves 5% or more, out is empty
        // and the caller shows the honest Already optimized
        // state instead of a <5% "result".
        val out = mutableListOf<SmartLevel>()
        for (level in generated) {
            if (isUseful(level.size) && out.none { it.size == level.size }) {
                out.add(level)
            } else {
                try { level.file.delete() } catch (_: Throwable) { }
            }
        }
        return out
    }

    /** Result of a Custom-size (target) Smart Compress (v0.1.149). */
    data class SmartTargetResult(
        val file: File?,
        val size: Long,
        val reached: Boolean,
        val smallestSize: Long,
        // v0.1.355: internal fail reason ("" on success) so a
        // failure is never an unexplained blank — logged and
        // distinguishable (cancelled / no-images / exception /
        // output-not-smaller / invalid), never shown raw.
        val failReason: String = ""
    )

    /**
     * Custom-size entry (v0.1.355): run the one-pass engine
     * below; if it returns nothing usable (null / not
     * smaller) on a shrinkable file, run the old proven
     * Smart strongest level (72 DPI / JPEG 20%) ONCE as a
     * fallback and return the smallest result — never
     * "Could not shrink" when the file can shrink. The user
     * still sees ONE progress flow: the one-pass percent is
     * capped at 95 and the fallback only advances 95->99
     * with the page counter held at the last page, so the
     * counter never restarts. Cancel stays cancel (no
     * fallback after a cancel).
     */
    fun compressSmartToTarget(
        input: File,
        outDir: File,
        targetBytes: Long,
        onProgress: ((page: Int, totalPages: Int, percent: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
        knownSizes: List<Triple<Int, Float, Long>> = emptyList()
    ): SmartTargetResult {
        val inputSize = input.length()
        var lastTotalPages = 0
        val first = try {
            compressSmartToTargetOneRun(
                input, outDir, targetBytes,
                onProgress = { page, totalPages, percent ->
                    lastTotalPages = totalPages
                    try { onProgress?.invoke(page, totalPages, percent) }
                    catch (_: Throwable) { }
                },
                isCancelled = isCancelled,
                knownSizes = knownSizes
            )
        } catch (e: Throwable) {
            Log.e(CUSTOM_TAG, "Custom one-run threw", e)
            SmartTargetResult(
                null, inputSize, false, inputSize,
                "exception:${e.javaClass.simpleName}"
            )
        }
        val firstUsable = first.file != null &&
            first.size in 1 until inputSize
        if (firstUsable) return first
        if (isCancelled?.invoke() == true ||
            first.failReason == "cancelled"
        ) {
            try { first.file?.delete() } catch (_: Throwable) { }
            return SmartTargetResult(
                null, inputSize, false, inputSize, "cancelled"
            )
        }
        if (targetBytes <= 0L || inputSize <= 0L ||
            targetBytes >= inputSize
        ) {
            try { first.file?.delete() } catch (_: Throwable) { }
            return first
        }
        Log.w(
            CUSTOM_TAG,
            "Custom one-run unusable (${first.failReason}); " +
                "Smart strongest fallback once"
        )
        try { first.file?.delete() } catch (_: Throwable) { }
        val fallbackFile = File(
            outDir, "custom_fallback_${System.currentTimeMillis()}.pdf"
        )
        val replaced = try {
            compressSmart(
                input, fallbackFile, 72, 0.20f,
                onPage = { page, totalPages ->
                    val total = maxOf(lastTotalPages, totalPages)
                    val percent = if (totalPages > 0) {
                        95 + page * 4 / totalPages
                    } else 95
                    try {
                        onProgress?.invoke(
                            total, total, percent.coerceIn(95, 99)
                        )
                    } catch (_: Throwable) { }
                },
                isCancelled = isCancelled
            )
        } catch (e: Throwable) {
            Log.e(CUSTOM_TAG, "Custom fallback threw", e)
            -1
        }
        if (isCancelled?.invoke() == true || replaced == -2) {
            try { fallbackFile.delete() } catch (_: Throwable) { }
            return SmartTargetResult(
                null, inputSize, false, inputSize, "cancelled"
            )
        }
        val fallbackSize =
            if (fallbackFile.exists()) fallbackFile.length() else 0L
        if (replaced < 0 || fallbackSize <= 0L ||
            fallbackSize >= inputSize
        ) {
            Log.w(
                CUSTOM_TAG,
                "Custom fallback also unusable replaced=$replaced " +
                    "size=$fallbackSize input=$inputSize"
            )
            try { fallbackFile.delete() } catch (_: Throwable) { }
            return SmartTargetResult(
                null, inputSize, false, inputSize,
                if (first.failReason.isNotEmpty()) {
                    first.failReason + "+fallback-failed"
                } else "fallback-failed"
            )
        }
        Log.i(
            CUSTOM_TAG,
            "Custom fallback result size=$fallbackSize " +
                "target=$targetBytes input=$inputSize"
        )
        return SmartTargetResult(
            fallbackFile, fallbackSize,
            fallbackSize <= targetBytes, fallbackSize
        )
    }

    /**
     * Custom-size Smart Compress — ONE RUN (v0.1.354, user:
     * "pages 1 to 390 ran about 10 times"). The v0.1.353
     * bounded search re-encoded the whole PDF up to 4 times,
     * so the page counter restarted again and again. Now
     * exactly ONE pass over the pages: the page counter goes
     * 1..N once, progress 0->100 once, one result.
     *
     * How the single pass still lands slightly BELOW the
     * target (10 MB -> about 9.8 MB, never exact, never
     * above, not far below):
     *  - pre-analysis of the parsed document: page count,
     *    every unique replaceable image and its stored size,
     *    so the non-image overhead is known up front;
     *  - the aim is 98% of the target; the image budget is
     *    aim minus overhead;
     *  - the starting level comes from real Smart sizes when
     *    known, else from the target ratio corrected by a
     *    small sample calibration (up to 3 representative
     *    images encoded in memory BEFORE page 1 — no page
     *    counter is shown for it, samples are discarded);
     *  - inside the pass, each image is encoded once at a
     *    finely interpolated level; its real size then
     *    adjusts the level for the REMAINING images
     *    (feedback), so early error is absorbed later in the
     *    same run instead of needing another run;
     *  - near the end (or with very few images) one image
     *    that lands far from its share is re-encoded once at
     *    a corrected level inside the same page — the page
     *    counter never restarts;
     *  - an image is only replaced when the replacement is
     *    genuinely smaller than the original stream, so the
     *    output can never grow past the original;
     *  - the quality floor is unchanged (24 DPI / JPEG 6%):
     *    a target below what the floor can reach returns the
     *    smallest honest result with reached=false.
     * Smart levels, WhatsApp Optimize and every other
     * algorithm are untouched. Cancel is checked between
     * pages/images and deletes the partial output.
     */
    private fun compressSmartToTargetOneRun(
        input: File,
        outDir: File,
        targetBytes: Long,
        onProgress: ((page: Int, totalPages: Int, percent: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
        // (dpi, quality, realSize) of already-computed Smart
        // levels for this same input, best quality first.
        knownSizes: List<Triple<Int, Float, Long>> = emptyList()
    ): SmartTargetResult {
        val inputSize = input.length()
        val output = File(
            outDir, "custom_${System.currentTimeMillis()}.pdf"
        )
        fun cancelled(): Boolean = isCancelled?.invoke() == true
        fun fail(reason: String): SmartTargetResult {
            Log.w(CUSTOM_TAG, "Custom one-run fail: $reason")
            try { output.delete() } catch (_: Throwable) { }
            return SmartTargetResult(
                null, inputSize, false, inputSize, reason
            )
        }
        if (targetBytes <= 0L || inputSize <= 0L) {
            return fail("invalid target=$targetBytes input=$inputSize")
        }
        val aim = minOf(
            CustomTargetMath.aimBytes(targetBytes), inputSize - 1
        ).coerceAtLeast(1L)
        return try {
            loadMixed(input, 16L).use { doc ->
                val totalPages = doc.numberOfPages
                if (totalPages <= 0) return fail("no-pages")

                // ---- Pre-analysis: unique replaceable images.
                // One entry per stored image stream, however
                // many pages reference it.
                class ImgInfo(
                    val image: PDImageXObject,
                    val origLen: Long,
                    val pageW: Float,
                    val pageH: Float
                )
                val infos = LinkedHashMap<COSStream, ImgInfo>()
                fun collect(
                    resources: PDResources?,
                    pageW: Float,
                    pageH: Float,
                    visited: MutableSet<COSDictionary>
                ) {
                    if (resources == null) return
                    if (!visited.add(resources.cosObject)) return
                    val names = try {
                        resources.xObjectNames?.toList()
                    } catch (_: Throwable) { null } ?: return
                    for (name in names) {
                        val xObject = try {
                            resources.getXObject(name)
                        } catch (_: Throwable) { null } ?: continue
                        when (xObject) {
                            is PDImageXObject -> {
                                val key = xObject.cosObject
                                if (!infos.containsKey(key)) {
                                    val pixels = xObject.width.toLong() *
                                        xObject.height.toLong()
                                    // Replaceable = the Smart rule
                                    // (large image) or bigger than
                                    // a page at the floor DPI, so
                                    // a tiny target can still
                                    // shrink it. Smaller images
                                    // stay byte-identical.
                                    val floorW = (pageW / 72f * 24f).toInt()
                                    val floorH = (pageH / 72f * 24f).toInt()
                                    if (pixels > 50_000L ||
                                        xObject.width > floorW ||
                                        xObject.height > floorH
                                    ) {
                                        val len = try {
                                            key.getLength()
                                        } catch (_: Throwable) { 0L }
                                        if (len > 0L) {
                                            infos[key] = ImgInfo(
                                                xObject, len, pageW, pageH
                                            )
                                        }
                                    }
                                }
                            }
                            is PDFormXObject -> collect(
                                xObject.resources, pageW, pageH, visited
                            )
                            else -> { }
                        }
                    }
                }
                // v0.1.355 FIX: fresh visited PER PAGE (like
                // Smart's downscaleImages). A shared set across
                // all pages skipped every page after the first
                // when pages share/inherit one resources
                // dictionary (merged PDFs) — collect found
                // almost nothing and the run failed in ~1s.
                // The set only guards form cycles within a page;
                // infos still dedupes by image stream.
                for (page in doc.pages) {
                    if (cancelled()) return fail("cancelled")
                    collect(
                        page.resources,
                        page.mediaBox.width, page.mediaBox.height,
                        java.util.Collections.newSetFromMap(
                            java.util.IdentityHashMap<COSDictionary, Boolean>()
                        )
                    )
                }
                Log.i(
                    CUSTOM_TAG,
                    "Custom collect pages=$totalPages " +
                        "images=${infos.size} input=$inputSize " +
                        "target=$targetBytes"
                )
                if (infos.isEmpty()) {
                    return fail("no-replaceable-images")
                }
                val totalOrigImageBytes = infos.values.sumOf { it.origLen }
                // Everything that is not a replaceable image
                // stream stays in the output: content, fonts,
                // kept images, structure. Add a small save
                // safety (xref/objects) inside the 98% aim.
                val rawOverhead = (inputSize - totalOrigImageBytes)
                    .coerceAtLeast(0L)
                val saveSafety = minOf(
                    totalPages.toLong() * 128L + 1024L,
                    (aim / 100L).coerceAtLeast(1024L)
                )
                val overhead = rawOverhead + saveSafety
                var remainingBudget = (aim - overhead)
                    .coerceAtMost(totalOrigImageBytes)
                var remainingOrig = totalOrigImageBytes

                // Encode one image at [level]; returns the
                // replacement and its real stream size, or
                // null when it cannot be encoded. The caller
                // closes the stream if it decides not to keep
                // the replacement.
                fun encodeAt(
                    info: ImgInfo, level: Double
                ): Pair<PDImageXObject, Long>? {
                    val (dpi, quality) =
                        CustomTargetMath.paramsAt(level)
                    val maxW = (info.pageW / 72f * dpi).toInt()
                        .coerceAtLeast(1)
                    val maxH = (info.pageH / 72f * dpi).toInt()
                        .coerceAtLeast(1)
                    val image = info.image
                    val bitmap = try {
                        image.image
                    } catch (_: Throwable) { null } ?: return null
                    try {
                        val needsDownscale = image.width > maxW ||
                            image.height > maxH
                        val scaled = if (needsDownscale) {
                            val scale = minOf(
                                maxW / bitmap.width.toFloat(),
                                maxH / bitmap.height.toFloat()
                            ).coerceAtMost(1f)
                            Bitmap.createScaledBitmap(
                                bitmap,
                                (bitmap.width * scale).toInt()
                                    .coerceAtLeast(1),
                                (bitmap.height * scale).toInt()
                                    .coerceAtLeast(1),
                                true
                            )
                        } else {
                            bitmap
                        }
                        // Same codec choice as Smart: JPEG, and
                        // lossless when it is genuinely smaller
                        // (screenshots / line art), modest
                        // opaque sizes only.
                        // v0.1.356 (H6): same alpha rule as
                        // Smart — transparency never to JPEG.
                        val transparent = hasRealTransparency(scaled)
                        val scaledPixels = scaled.width.toLong() *
                            scaled.height.toLong()
                        if (transparent &&
                            scaledPixels <= 3_000_000L
                        ) {
                            val losslessOnly = try {
                                LosslessFactory.createFromImage(
                                    doc, scaled
                                )
                            } catch (_: Throwable) { null }
                            if (scaled !== bitmap) {
                                try { scaled.recycle() } catch (_: Throwable) { }
                            }
                            val madeOnly = losslessOnly ?: return null
                            val sizeOnly = try {
                                madeOnly.getCOSStream().getLength()
                            } catch (_: Throwable) { -1L }
                            if (sizeOnly <= 0L) {
                                try {
                                    madeOnly.getCOSStream().close()
                                } catch (_: Throwable) { }
                                return null
                            }
                            return madeOnly to sizeOnly
                        }
                        val toEncode = if (transparent) {
                            flattenOnWhite(scaled)
                        } else {
                            scaled
                        }
                        val jpeg = try {
                            JPEGFactory.createFromImage(
                                doc, toEncode, quality
                            )
                        } catch (_: Throwable) { null }
                        var result = jpeg
                        if (!toEncode.hasAlpha() &&
                            scaledPixels <= 3_000_000L
                        ) {
                            val lossless = try {
                                LosslessFactory.createFromImage(
                                    doc, toEncode
                                )
                            } catch (_: Throwable) { null }
                            if (lossless != null) {
                                if (jpeg == null) {
                                    result = lossless
                                } else {
                                    val jpegSize = try {
                                        jpeg.getCOSStream().getLength()
                                    } catch (_: Throwable) { -1L }
                                    val losslessSize = try {
                                        lossless.getCOSStream()
                                            .getLength()
                                    } catch (_: Throwable) { -1L }
                                    if (losslessSize > 0 &&
                                        (jpegSize <= 0 ||
                                            losslessSize < jpegSize)
                                    ) {
                                        try {
                                            jpeg.getCOSStream().close()
                                        } catch (_: Throwable) { }
                                        result = lossless
                                    } else {
                                        try {
                                            lossless.getCOSStream()
                                                .close()
                                        } catch (_: Throwable) { }
                                    }
                                }
                            }
                        }
                        if (toEncode !== scaled) {
                            try { toEncode.recycle() } catch (_: Throwable) { }
                        }
                        if (scaled !== bitmap) {
                            try { scaled.recycle() } catch (_: Throwable) { }
                        }
                        val made = result ?: return null
                        val size = try {
                            made.getCOSStream().getLength()
                        } catch (_: Throwable) { -1L }
                        if (size <= 0L) {
                            try {
                                made.getCOSStream().close()
                            } catch (_: Throwable) { }
                            return null
                        }
                        return made to size
                    } catch (e: Throwable) {
                        // One bad image must never kill the run.
                        Log.w(
                            CUSTOM_TAG,
                            "Custom encode failed: " +
                                "${e.javaClass.simpleName}: ${e.message}"
                        )
                        return null
                    } finally {
                        // v0.1.355 FIX: do NOT recycle [bitmap] —
                        // it is PDFBox's cached decode for this
                        // PDImageXObject (SoftReference); the
                        // sample calibration / near-end retry /
                        // apply pass reuses the same instance and
                        // a recycled bitmap throws. Only the
                        // scaled copy above (ours) is recycled.
                    }
                }

                // ---- Starting level.
                var level = CustomTargetMath.levelFromKnownSizes(
                    knownSizes, aim
                ) ?: CustomTargetMath.initialLevel(
                    targetBytes, inputSize
                )
                if (knownSizes.isEmpty() && infos.isNotEmpty() &&
                    remainingBudget > 0L
                ) {
                    // Sample calibration BEFORE page 1: up to 3
                    // images spread over the document's image
                    // bytes, encoded in memory at the starting
                    // level and discarded. This measures this
                    // PDF's real bytes-per-level instead of
                    // guessing, so the one pass starts close.
                    val ordered = infos.values.toList()
                    val sampleIdx = sortedSetOf(
                        0, ordered.size / 2, ordered.lastIndex
                    )
                    var sampleOrig = 0L
                    var sampleMade = 0L
                    for (i in sampleIdx) {
                        if (cancelled()) return fail("cancelled")
                        val info = ordered[i]
                        // A huge sample image costs as much as
                        // its page will; cap the calibration
                        // work to representative sizes.
                        if (info.origLen > inputSize / 4 &&
                            ordered.size > 3
                        ) continue
                        val made = encodeAt(info, level) ?: continue
                        sampleOrig += info.origLen
                        sampleMade += made.second
                        try {
                            made.first.getCOSStream().close()
                        } catch (_: Throwable) { }
                    }
                    if (sampleOrig > 0L && sampleMade > 0L &&
                        remainingOrig > 0L
                    ) {
                        val observed = sampleMade.toDouble() /
                            sampleOrig.toDouble()
                        val needed = remainingBudget.toDouble() /
                            remainingOrig.toDouble()
                        level = CustomTargetMath.levelForRatio(
                            needed, observed, level,
                            maxMove = CustomTargetMath.ladder.size
                                .toDouble()
                        )
                    }
                }
                if (remainingBudget <= 0L) {
                    // Even the overhead alone meets the aim:
                    // strongest floor, smallest honest result.
                    level = CustomTargetMath.ladder.lastIndex
                        .toDouble()
                }

                // ---- The single pass. Pages 1..N, once.
                val replacements =
                    java.util.IdentityHashMap<COSStream, PDImageXObject?>()
                var observedRatio = -1.0
                val fewImages = infos.size <= 6

                fun processImage(info: ImgInfo): PDImageXObject? {
                    val share = if (remainingOrig > 0L) {
                        remainingBudget.toDouble() *
                            info.origLen.toDouble() /
                            remainingOrig.toDouble()
                    } else 0.0
                    var made = encodeAt(info, level)
                    // End-of-run / few-image correction: when
                    // there are not enough images left for the
                    // feedback to absorb a big miss, re-encode
                    // THIS image once at a corrected level,
                    // inside the same page. The page counter
                    // never restarts.
                    val remainingAfter = remainingOrig - info.origLen
                    val nearEnd = fewImages ||
                        remainingAfter < info.origLen * 2
                    if (made != null && nearEnd && share > 0.0) {
                        val size = made.second.toDouble()
                        val tooBig = size > share * 1.10 &&
                            level < CustomTargetMath.ladder
                                .lastIndex.toDouble()
                        val tooSmall = size < share * 0.70 &&
                            size < info.origLen.toDouble() &&
                            level > 0.0
                        if (tooBig || tooSmall) {
                            val corrected =
                                CustomTargetMath.levelForRatio(
                                    share / info.origLen.toDouble(),
                                    size / info.origLen.toDouble(),
                                    level, maxMove = 4.0
                                )
                            if (corrected != level) {
                                val retry = encodeAt(info, corrected)
                                if (retry != null) {
                                    val keepRetry = if (tooBig) {
                                        retry.second < made.second
                                    } else {
                                        retry.second.toDouble() <=
                                            share * 1.02 &&
                                            retry.second > made.second
                                    }
                                    if (keepRetry) {
                                        try {
                                            made.first.getCOSStream()
                                                .close()
                                        } catch (_: Throwable) { }
                                        made = retry
                                        level = corrected
                                    } else {
                                        try {
                                            retry.first.getCOSStream()
                                                .close()
                                        } catch (_: Throwable) { }
                                    }
                                }
                            }
                        }
                    }
                    // Keep a replacement only when genuinely
                    // smaller than the original stream.
                    val keep = made != null &&
                        made.second < info.origLen
                    val actualBytes = if (keep) {
                        made!!.second
                    } else {
                        if (made != null) {
                            try {
                                made.first.getCOSStream().close()
                            } catch (_: Throwable) { }
                        }
                        info.origLen
                    }
                    // Feedback for the remaining images.
                    remainingBudget -= actualBytes
                    remainingOrig -= info.origLen
                    val ratio = actualBytes.toDouble() /
                        info.origLen.toDouble()
                    observedRatio = if (observedRatio < 0.0) {
                        ratio
                    } else {
                        observedRatio * 0.7 + ratio * 0.3
                    }
                    if (remainingOrig > 0L) {
                        level = if (remainingBudget <= 0L) {
                            CustomTargetMath.ladder.lastIndex
                                .toDouble()
                        } else {
                            CustomTargetMath.levelForRatio(
                                remainingBudget.toDouble() /
                                    remainingOrig.toDouble(),
                                observedRatio, level
                            )
                        }
                    }
                    return if (keep) made!!.first else null
                }

                fun applyToResources(
                    resources: PDResources?,
                    visited: MutableSet<COSDictionary>
                ) {
                    if (resources == null) return
                    if (!visited.add(resources.cosObject)) return
                    val names = try {
                        resources.xObjectNames?.toList()
                    } catch (_: Throwable) { null } ?: return
                    for (name in names) {
                        if (cancelled()) return
                        val xObject = try {
                            resources.getXObject(name)
                        } catch (_: Throwable) { null } ?: continue
                        when (xObject) {
                            is PDImageXObject -> {
                                val key = xObject.cosObject
                                val info = infos[key] ?: continue
                                if (!replacements.containsKey(key)) {
                                    replacements[key] =
                                        processImage(info)
                                }
                                val replacement = replacements[key]
                                if (replacement != null) {
                                    try {
                                        resources.put(name, replacement)
                                    } catch (_: Throwable) { }
                                }
                            }
                            is PDFormXObject -> applyToResources(
                                xObject.resources, visited
                            )
                            else -> { }
                        }
                    }
                }

                var pageIndex = 0
                for (page in doc.pages) {
                    if (cancelled()) return fail("cancelled")
                    pageIndex++
                    // Cap at 95: 95->99 is reserved so a
                    // fallback (if ever needed) continues the
                    // same progress flow instead of restarting.
                    val percent = (pageIndex * 95 / totalPages)
                        .coerceIn(0, 95)
                    try {
                        onProgress?.invoke(pageIndex, totalPages, percent)
                    } catch (_: Throwable) { }
                    // v0.1.355 FIX: fresh visited per page —
                    // see collect above. Replacements still
                    // dedupe by image stream, and the same
                    // replacement is put into every page's
                    // resources that reference the image.
                    applyToResources(
                        page.resources,
                        java.util.Collections.newSetFromMap(
                            java.util.IdentityHashMap<COSDictionary, Boolean>()
                        )
                    )
                }
                if (cancelled()) return fail("cancelled")
                val keptCount =
                    replacements.values.count { it != null }
                Log.i(
                    CUSTOM_TAG,
                    "Custom apply kept=$keptCount of " +
                        "${infos.size} images"
                )
                if (keptCount == 0) {
                    return fail("no-image-kept-smaller")
                }
                try {
                    doc.documentInformation = PDDocumentInformation()
                } catch (_: Throwable) { }
                doc.save(output)
            }
            if (cancelled()) return fail("cancelled")
            val size = if (output.exists()) output.length() else 0L
            if (size <= 0L || size >= inputSize) {
                // Never hand back a file that is not smaller
                // than the original.
                return fail(
                    "output-not-smaller size=$size input=$inputSize"
                )
            }
            Log.i(
                CUSTOM_TAG,
                "Custom one-run result size=$size " +
                    "target=$targetBytes input=$inputSize"
            )
            SmartTargetResult(
                output, size, size <= targetBytes, size
            )
        } catch (e: Throwable) {
            Log.e(CUSTOM_TAG, "Custom one-run exception", e)
            fail("exception:${e.javaClass.simpleName}:${e.message}")
        }
    }

    /** v0.1.356 (H8): replacements already made in ONE
     *  compressSmart run, so a repeated logo/header is encoded
     *  once, not once per page. Three safe keys, all scoped to
     *  the same maxW/maxH (quality is fixed for the run):
     *  - [byStream]: the same image stream object referenced by
     *    many pages (null = deterministically left unchanged);
     *  - [encoded]: replacement streams — a resources dict or
     *    form shared across pages re-encounters its own
     *    replacement on the next page and must not re-encode it
     *    (JPEG-of-JPEG quality loss, 390 times);
     *  - [byBucket]: distinct stream copies with identical
     *    content, verified by the full [imageIdentityKey]
     *    (rendering dict + decoded-bytes hash, the Lossless
     *    dedup identity). The cheap bucket (max size, image
     *    size, stream length) means unique page images are
     *    never hashed — only a same-size/same-length repeat
     *    candidate is. Reusing one replacement object for many
     *    references is the Merge-result pattern: PDFBox writes
     *    the shared stream once. No bitmaps are held. */
    private class SmartImageCache {
        val byStream =
            java.util.IdentityHashMap<COSStream, HashMap<Long, PDImageXObject?>>()
        val encoded =
            java.util.IdentityHashMap<COSStream, MutableSet<Long>>()
        val byBucket = HashMap<String, MutableList<ContentEntry>>()

        class ContentEntry(
            val original: COSStream,
            val replacement: PDImageXObject
        ) {
            var identity: String? = null
            var identityTried = false
        }
    }

    /** [downscaleImage] through the per-run [SmartImageCache]:
     *  identical image + identical max size returns the first
     *  replacement instead of decoding/encoding again. Every
     *  miss runs the unchanged [downscaleImage], so quality,
     *  codec choice and size decisions are exactly as before;
     *  a failed encode (null for a large image) is NOT cached,
     *  so a later page retries exactly as before. */
    private fun downscaleImageCached(
        doc: PDDocument,
        image: PDImageXObject,
        maxW: Int,
        maxH: Int,
        quality: Float,
        cache: SmartImageCache
    ): PDImageXObject? {
        val stream = image.cosObject
        val maxKey = (maxW.toLong() shl 32) or
            (maxH.toLong() and 0xFFFFFFFFL)
        // Already our replacement at this max size: leave it.
        if (cache.encoded[stream]?.contains(maxKey) == true) {
            return null
        }
        cache.byStream[stream]?.let { byMax ->
            if (byMax.containsKey(maxKey)) return byMax[maxKey]
        }
        // Same gate as downscaleImage: a small image that fits
        // is left unchanged — cache that decision, never hash it.
        val needsEncode = image.width > maxW || image.height > maxH ||
            image.width.toLong() * image.height.toLong() > 50_000L
        if (!needsEncode) {
            cache.byStream.getOrPut(stream) { HashMap() }[maxKey] = null
            return null
        }
        // Identical-copy lookup, only when a cheap-bucket twin
        // was already encoded in this run.
        val streamLength = try {
            stream.getLength()
        } catch (_: Throwable) {
            -1L
        }
        val bucket = if (streamLength > 0L) {
            "$maxKey|${image.width}x${image.height}|$streamLength"
        } else {
            null
        }
        var identity: String? = null
        var identityTried = false
        if (bucket != null) {
            val entries = cache.byBucket[bucket]
            if (!entries.isNullOrEmpty()) {
                identity = imageIdentityKey(stream)
                identityTried = true
                if (identity != null) {
                    for (entry in entries) {
                        if (!entry.identityTried) {
                            entry.identity =
                                imageIdentityKey(entry.original)
                            entry.identityTried = true
                        }
                        if (entry.identity == identity) {
                            cache.byStream.getOrPut(stream) {
                                HashMap()
                            }[maxKey] = entry.replacement
                            return entry.replacement
                        }
                    }
                }
            }
        }
        val replacement = downscaleImage(doc, image, maxW, maxH, quality)
        if (replacement != null) {
            cache.byStream.getOrPut(stream) { HashMap() }[maxKey] =
                replacement
            cache.encoded.getOrPut(replacement.cosObject) {
                mutableSetOf()
            }.add(maxKey)
            if (bucket != null) {
                val entry = SmartImageCache.ContentEntry(
                    stream, replacement
                )
                entry.identity = identity
                entry.identityTried = identityTried
                cache.byBucket.getOrPut(bucket) {
                    mutableListOf()
                }.add(entry)
            }
        }
        return replacement
    }

    /** Walk a page's XObjects (including nested Form XObjects) and downscale images. Returns the count replaced. */
    private fun downscaleImages(
        doc: PDDocument,
        resources: PDResources?,
        maxW: Int,
        maxH: Int,
        quality: Float,
        // (L-7): forms visited on THIS call, by object identity —
        // a self-referencing form recursed forever and overflowed
        // the stack. A fresh set per top-level call (the default);
        // normal nested forms have distinct dictionaries, so they
        // still extract fully.
        visited: MutableSet<COSDictionary> = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<COSDictionary, Boolean>()
        ),
        isCancelled: (() -> Boolean)? = null,
        // v0.1.356 (H8): shared across all pages of one
        // compressSmart run (see SmartImageCache).
        cache: SmartImageCache = SmartImageCache()
    ): Int {
        if (resources == null) return 0
        if (!visited.add(resources.cosObject)) return 0
        var count = 0
        val names = resources.xObjectNames?.toList() ?: return 0
        for (name in names) {
            if (isCancelled?.invoke() == true) return count
            val xObject = try {
                resources.getXObject(name)
            } catch (_: Throwable) {
                continue
            } ?: continue
            when (xObject) {
                is PDImageXObject -> {
                    val replacement = downscaleImageCached(
                        doc, xObject, maxW, maxH, quality, cache
                    )
                    if (replacement != null) {
                        resources.put(name, replacement)
                        count++
                    }
                }
                is PDFormXObject -> count += downscaleImages(
                    doc, xObject.resources, maxW, maxH, quality,
                    visited, isCancelled, cache
                )
            }
        }
        return count
    }

    /**
     * Downscale one image to fit [maxW] x [maxH], re-encoded as JPEG.
     * Also re-encodes a large image as JPEG even when it fits the
     * page — INCLUDING images already stored as JPEG. A JPEG saved
     * at quality 95–100 (camera / scanner PDFs) shrinks 30–50% at
     * JPEG 82%, and the old code skipped those entirely, so Smart
     * Compress found "0 images" on the most common PDFs. Returns
     * null if the image was left unchanged.
     */
    /** v0.1.356 (H6): true when the bitmap really has
     *  transparent pixels (sampled grid — a logo's clear area
     *  is large). JPEGFactory drops alpha, so a transparent
     *  logo re-encoded as JPEG came back as an opaque black
     *  box. Such images must go lossless (SMask preserved)
     *  or, when huge, be flattened on white — never black. */
    private fun hasRealTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        return try {
            val stepX = maxOf(1, bitmap.width / 128)
            val stepY = maxOf(1, bitmap.height / 128)
            var y = 0
            while (y < bitmap.height) {
                var x = 0
                while (x < bitmap.width) {
                    if (android.graphics.Color.alpha(
                            bitmap.getPixel(x, y)
                        ) < 250
                    ) return true
                    x += stepX
                }
                y += stepY
            }
            false
        } catch (_: Throwable) {
            true
        }
    }

    private fun downscaleImage(
        doc: PDDocument,
        image: PDImageXObject,
        maxW: Int,
        maxH: Int,
        quality: Float
    ): PDImageXObject? {
        val needsDownscale = image.width > maxW || image.height > maxH
        // v0.1.177 FIX (poor compression): re-encode EVERY large image
        // as JPEG at [quality], including images already stored as
        // JPEG. The old code skipped JPEGs entirely (isJpeg → no
        // re-encode), so Smart Compress reported "already optimized"
        // on JPEG-heavy PDFs — the most common kind. Callers only
        // keep outputs smaller than the original, so a re-encode
        // that grows the file is discarded, never handed back.
        val pixelCount = image.width.toLong() * image.height.toLong()
        val needsReencode = pixelCount > 50_000L
        if (!needsDownscale && !needsReencode) return null
        return try {
            val bitmap = image.image ?: return null
            try {
                val scaled = if (needsDownscale) {
                    val scale = minOf(
                        maxW / bitmap.width.toFloat(),
                        maxH / bitmap.height.toFloat()
                    )
                    Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    bitmap
                }
                // v0.1.178 FIX (v0.1.177 regression — 26% became 1%):
                // pick the better codec per image by comparing the
                // ACTUAL factory outputs. v0.1.177 measured PNG bytes
                // (which use per-row filters) as a proxy for
                // LosslessFactory, but LosslessFactory writes raw RGB +
                // Flate with NO predictor, so it was far bigger than the
                // proxy said. Now both real outputs are created and
                // their true stream lengths compared; the loser is
                // closed (the pattern LosslessFactory itself uses, and
                // PDFBox does not write unreferenced objects, verified
                // by test — so no bloat). Photos win as JPEG;
                // screenshots / line art win lossless. Lossless is only
                // attempted for modest opaque sizes (<= 3 MP, no alpha)
                // — for huge photos JPEG wins anyway and Flate would be
                // very slow.
                // v0.1.356 (H6): real transparency never goes
                // to JPEG (black box). Small/medium: lossless
                // keeps the SMask. Huge: flatten on white.
                val transparent = hasRealTransparency(scaled)
                val scaledPixels = scaled.width.toLong() * scaled.height.toLong()
                if (transparent && scaledPixels <= 3_000_000L) {
                    val losslessOnly = try {
                        LosslessFactory.createFromImage(doc, scaled)
                    } catch (_: Throwable) { null }
                    if (scaled !== bitmap) scaled.recycle()
                    return losslessOnly
                }
                val toEncode = if (transparent) flattenOnWhite(scaled) else scaled
                val jpeg = try { JPEGFactory.createFromImage(doc, toEncode, quality) } catch (_: Throwable) { null }
                var result = jpeg
                if (!toEncode.hasAlpha() && scaledPixels <= 3_000_000L) {
                    val lossless = try { LosslessFactory.createFromImage(doc, toEncode) } catch (_: Throwable) { null }
                    if (lossless != null) {
                        if (jpeg == null) {
                            result = lossless
                        } else {
                            val jpegSize = try { jpeg.getCOSStream().getLength() } catch (_: Throwable) { -1L }
                            val losslessSize = try { lossless.getCOSStream().getLength() } catch (_: Throwable) { -1L }
                            if (losslessSize > 0 && (jpegSize <= 0 || losslessSize < jpegSize)) {
                                try { jpeg.getCOSStream().close() } catch (_: Throwable) { }
                                result = lossless
                            } else {
                                try { lossless.getCOSStream().close() } catch (_: Throwable) { }
                            }
                        }
                    }
                }
                if (toEncode !== scaled) toEncode.recycle()
                if (scaled !== bitmap) scaled.recycle()
                result
            } finally {
                // v0.1.260 (audit H14): the decoded image bitmap leaked —
                // every image in every page stayed in memory until GC.
                // Recycle it now that the factories have encoded it
                // into the PDF stream (they copy the pixels synchronously).
                try { bitmap.recycle() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Result of building a PDF from images (P-M4): [ok] plus the
     *  file names that could not be decoded and were skipped, so
     *  the caller can say "N pages skipped" instead of silently
     *  handing back a shorter PDF. */
    data class ImagePdfResult(val ok: Boolean, val skipped: List<String>)

    /** Flatten a bitmap with alpha onto white (P-M7): JPEG has no
     *  alpha channel, so a transparent PNG encoded straight to
     *  JPEG gets a black background. White matches a printed page.
     *  Returns the original bitmap unchanged when it has no alpha. */
    private fun flattenOnWhite(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return out
    }

    /** One image per page, fit to an A4 page. */
    fun imageToPdf(imageFile: File, output: File): ImagePdfResult {
        return imageToPdf(listOf(imageFile), output)
    }

    /**
     * Image to PDF (multi-page): one A4 page per image, each image
     * scaled to fit with a small margin. Used by the scanner, which
     * combines several scanned photos into a single PDF.
     */
    fun imageToPdf(imageFiles: List<File>, output: File): ImagePdfResult {
        return imageToPdf(imageFiles, output, PDRectangle.A4)
    }

    /**
     * Image to PDF (multi-page) with a chosen page size (v0.1.132):
     * A4 or Letter, portrait or landscape (the caller passes the
     * rectangle already oriented). Used by Image to PDF's
     * multi-page screen. Same lossless engine as the A4 version —
     * one page per image, scaled to fit with a small margin.
     */
    fun imageToPdf(imageFiles: List<File>, output: File, pageRect: PDRectangle): ImagePdfResult {
        // (I-H3): decode EXIF-aware — a portrait photo's pixels
        // are stored landscape with a rotation tag, and the raw
        // decode embedded them sideways. (P-M7): no flattening
        // here — LosslessFactory keeps the alpha channel, so a
        // transparent PNG stays transparent instead of going black.
        val skipped = mutableListOf<String>()
        return try {
            PDDocument().use { doc ->
                var added = 0
                for (imageFile in imageFiles) {
                    try {
                        // (L-S6): one undecodable page must not
                        // fail the whole export — skip it and
                        // keep the remaining pages.
                        // v0.1.356: bounded decode (was full-res:
                        // a 108 MP image OOMed the export).
                        val bitmap = FileUtils.decodeBitmapWithExif(imageFile.absolutePath, 3508)
                        if (bitmap == null) {
                            skipped.add(imageFile.name)
                            continue
                        }
                        try {
                            // v0.1.356: create the image BEFORE
                            // adding the page — a factory failure
                            // used to leave a blank page behind.
                            val image = LosslessFactory.createFromImage(doc, bitmap)
                            val page = PDPage(pageRect)
                            doc.addPage(page)
                            PDPageContentStream(doc, page).use { content ->
                                val pageWidth = page.mediaBox.width
                                val pageHeight = page.mediaBox.height
                                val scale = minOf(
                                    pageWidth / bitmap.width.toFloat(),
                                    pageHeight / bitmap.height.toFloat()
                                ) * 0.95f
                                val width = bitmap.width * scale
                                val height = bitmap.height * scale
                                val x = (pageWidth - width) / 2f
                                val y = (pageHeight - height) / 2f
                                content.drawImage(image, x, y, width, height)
                            }
                        } finally {
                            // (v0.1.260, audit L-P6): recycle even when
                            // the image factory throws — the old code
                            // only recycled after a successful draw.
                            try { bitmap.recycle() } catch (_: Throwable) { }
                        }
                        added++
                    } catch (_: Throwable) {
                        // (I-M8): one THROWING page (not just an
                        // undecodable one) must not fail the whole
                        // export either — skip it and keep going.
                        skipped.add(imageFile.name)
                        continue
                    }
                }
                // (L-S6): only fail when NO page could be
                // added at all — never save an empty PDF.
                if (added == 0) return ImagePdfResult(false, skipped)
                doc.save(output)
            }
            ImagePdfResult(true, skipped)
        } catch (_: Throwable) {
            ImagePdfResult(false, skipped)
        }
    }

    /**
     * Image to PDF, optimized for scanned pages.
     *
     * The plain imageToPdf uses LosslessFactory, which embeds each
     * photo as lossless PNG — a 12 MP phone photo becomes ~10 MB
     * in the PDF, so 2 photos = 22 MB. That is what the user
     * reported ("capture panuna pdf 22 mb pothu 2 photo kae").
     *
     * This version downscales each page to A4 print resolution
     * (longest side 2000 px, about 200 DPI) and embeds it as
     * JPEG quality 80. A 2-page scan is about 1 MB instead of
     * 22 MB, and the text stays crisp at print size.
     *
     * It is the "Compressed" tier of the export dialog — see
     * [imageToPdfOriginal] and [imageToPdfExtreme].
     */
    fun imageToPdfOptimized(imageFiles: List<File>, output: File): ImagePdfResult {
        return imageToPdfQuality(imageFiles, output, 2000, 0.8f)
    }

    /**
     * "Original Quality" export: the pages at FULL camera
     * resolution, JPEG quality 95 — no downscaling at all.
     * Biggest file, best quality. A 2-page 12 MP scan is
     * roughly 4–8 MB instead of 22 MB (lossless PNG).
     */
    fun imageToPdfOriginal(imageFiles: List<File>, output: File): ImagePdfResult {
        return imageToPdfQuality(imageFiles, output, Int.MAX_VALUE, 0.95f)
    }

    /**
     * "Extreme Compress" export: longest side 1200 px, JPEG
     * quality 60. Smallest file, for sharing over WhatsApp or
     * slow connections. A 2-page scan is a few hundred KB.
     */
    fun imageToPdfExtreme(imageFiles: List<File>, output: File): ImagePdfResult {
        return imageToPdfQuality(imageFiles, output, 1200, 0.6f)
    }

    /** Shared engine for the three export tiers. [maxSidePx] is
     *  the longest side allowed (Int.MAX_VALUE = no downscale),
     *  [jpegQuality] is the JPEG quality (0–1). */
    fun imageToPdfQuality(
        imageFiles: List<File>,
        output: File,
        maxSidePx: Int,
        jpegQuality: Float
    ): ImagePdfResult {
        return imageToPdfQuality(imageFiles, output, maxSidePx, jpegQuality, PDRectangle.A4)
    }

    /** Same tier engine with a chosen page size (v0.1.133,
     *  Batch 17): Image to PDF's size chooser builds all three
     *  tiers on the user's A4/Letter + Portrait/Landscape page,
     *  so the sizes shown are the real sizes for that page. */
    fun imageToPdfQuality(
        imageFiles: List<File>,
        output: File,
        maxSidePx: Int,
        jpegQuality: Float,
        pageRect: PDRectangle
    ): ImagePdfResult {
        // (I-H3): decode EXIF-aware — a portrait photo's pixels
        // are stored landscape with a rotation tag, and the raw
        // decode embedded them sideways while the thumbs showed
        // them upright. The decode cap also downsamples at decode
        // time instead of full-res-then-downscale.
        val skipped = mutableListOf<String>()
        return try {
            PDDocument().use { doc ->
                var added = 0
                for (imageFile in imageFiles) {
                    try {
                        // (L-S6): one undecodable page must not
                        // fail the whole tier — skip it and keep
                        // the remaining pages.
                        val original = FileUtils.decodeBitmapWithExif(
                            imageFile.absolutePath,
                            // v0.1.356: Original tier decode is
                            // bounded at 5000px (was unbounded
                            // full-res — OOM on huge images);
                            // normal scan/photo pages are under
                            // this and unchanged.
                            if (maxSidePx == Int.MAX_VALUE) 5000 else maxSidePx
                        )
                        if (original == null) {
                            skipped.add(imageFile.name)
                            continue
                        }
                        try {
                            val bitmap = downscaleForPrint(original, maxSidePx)
                            // (P-M7): JPEG has no alpha — flatten a
                            // transparent image onto white first, or
                            // the transparent areas come out black.
                            val flat = flattenOnWhite(bitmap)
                            try {
                                // v0.1.356: image before page —
                                // no blank page on failure.
                                val image = JPEGFactory.createFromImage(doc, flat, jpegQuality)
                                val page = PDPage(pageRect)
                                doc.addPage(page)
                                PDPageContentStream(doc, page).use { content ->
                                    val pageWidth = page.mediaBox.width
                                    val pageHeight = page.mediaBox.height
                                    val scale = minOf(
                                        pageWidth / bitmap.width.toFloat(),
                                        pageHeight / bitmap.height.toFloat()
                                    ) * 0.95f
                                    val width = bitmap.width * scale
                                    val height = bitmap.height * scale
                                    val x = (pageWidth - width) / 2f
                                    val y = (pageHeight - height) / 2f
                                    content.drawImage(image, x, y, width, height)
                                }
                            } finally {
                                // (v0.1.260, audit L-P6): recycle the
                                // downscaled / flattened copies even
                                // when the factory throws; the
                                // original is recycled by the outer
                                // finally below.
                                if (flat !== bitmap) {
                                    try { flat.recycle() } catch (_: Throwable) { }
                                }
                                if (bitmap !== original) {
                                    try { bitmap.recycle() } catch (_: Throwable) { }
                                }
                            }
                        } finally {
                            try { original.recycle() } catch (_: Throwable) { }
                        }
                        added++
                    } catch (_: Throwable) {
                        // (I-M8): one THROWING page (e.g. the JPEG
                        // factory OOMing on a huge page) must not
                        // fail the whole tier — skip it and keep
                        // the remaining pages.
                        skipped.add(imageFile.name)
                        continue
                    }
                }
                // (L-S6): only fail when NO page could be
                // added at all — never save an empty PDF.
                if (added == 0) return ImagePdfResult(false, skipped)
                doc.save(output)
            }
            ImagePdfResult(true, skipped)
        } catch (_: Throwable) {
            ImagePdfResult(false, skipped)
        }
    }

    /** Downscale a bitmap so its longest side is at most [maxSide]
     *  px (A4 at about 200 DPI for 2000 — crisp for print, small
     *  in a PDF). Returns the original bitmap unchanged if it is
     *  already small, or if [maxSide] is Int.MAX_VALUE. */
    private fun downscaleForPrint(bitmap: Bitmap, maxSide: Int = 2000): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxSide) return bitmap
        val scale = maxSide.toFloat() / longest
        val newWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val newHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
    }

    /**
     * Rotate every page by [degrees] (90, 180 or 270). Adds to the
     * page's existing rotation, so rotating twice works as expected.
     * Returns true on success.
     */
    fun rotate(input: File, output: File, degrees: Int): Boolean {
        return rotate(input, output, degrees, null)
    }

    /** Rotate only [pageOneBased] (1-based), or every page when null. */
    fun rotate(input: File, output: File, degrees: Int, pageOneBased: Int?): Boolean {
        return try {
            loadMixed(input).use { doc ->
                if (pageOneBased == null) {
                    for (page in doc.pages) {
                        page.rotation = (page.rotation + degrees) % 360
                    }
                } else {
                    // (v0.1.260, audit L-P11): bounds-check the
                    // single-page path — getPage throws out of
                    // range, and this path is only called with null
                    // today, so the check is latent protection.
                    if (pageOneBased < 1 || pageOneBased > doc.numberOfPages) return false
                    val page = doc.getPage(pageOneBased - 1)
                    page.rotation = (page.rotation + degrees) % 360
                }
                doc.save(output)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Rotate each page by its own delta (1-based page -> degrees
     * to add, e.g. 90 / 180 / 270). Pages absent from [rotations],
     * or with a 0 delta, are untouched. One load + one save, so a
     * 48-page mixed rotation is a single pass. (v0.1.258 Rotate
     * redesign — per-page mode.)
     */
    fun rotatePages(input: File, output: File, rotations: Map<Int, Int>): Boolean {
        return try {
            loadMixed(input).use { doc ->
                for ((pageOneBased, deg) in rotations) {
                    val d = ((deg % 360) + 360) % 360
                    if (d == 0) continue
                    if (pageOneBased < 1 || pageOneBased > doc.numberOfPages) continue
                    val page = doc.getPage(pageOneBased - 1)
                    page.rotation = (page.rotation + d) % 360
                }
                doc.save(output)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Watermark: stamp [text] diagonally across every page, in
     * semi-transparent light grey, so the content stays readable
     * underneath. Returns the number of pages actually stamped
     * (P-M8) — 0 on failure. The old Boolean let the UI claim
     * "Watermark on N pages" for pages whose stamp had thrown.
     */
    /**
     * Watermark (v0.1.153, Fix #28 — options version).
     * [opts.position]: 0 = centre diagonal, 1 = centre horizontal,
     * 2 = top centre, 3 = bottom centre, 4 = top-left, 5 = top-right,
     * 6 = bottom-left, 7 = bottom-right. Opacity 0..1, rotation in
     * degrees, colour as 0xRRGGBB. Pages outside fromPage..toPage are
     * left untouched. The old 3-arg call keeps working via defaults.
     */
    data class WatermarkOptions(
        val position: Int = 0,
        val opacity: Float = 0.35f,
        val fontSizePt: Float = 48f,
        val colorRgb: Int = 0xB4B4B4,
        val rotationDeg: Float = 45f,
        val fromPage: Int = 1,
        val toPage: Int = Int.MAX_VALUE
    )

    fun watermark(
        input: File, output: File, text: String,
        opts: WatermarkOptions = WatermarkOptions()
    ): Int {
        return try {
            var stamped = 0
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                val to = minOf(opts.toPage, total)
                val font = PDType1Font.HELVETICA_BOLD
                val size = opts.fontSizePt
                // v0.1.356: Helvetica (WinAnsi) cannot encode
                // Tamil / emoji / ₹ — getStringWidth/showText
                // threw per page and the watermark silently
                // failed. Such text is rendered with the
                // system font to a transparent bitmap (rotation
                // baked in) and stamped as an image instead;
                // plain Latin text keeps the exact old path.
                val needsBitmap = try {
                    font.getStringWidth(text); false
                } catch (_: Throwable) { true }
                var wmImage: PDImageXObject? = null
                var wmWPt = 0f
                var wmHPt = 0f
                if (needsBitmap) {
                    val scaleUp = 3f
                    val paint = android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG
                    ).apply {
                        textSize = size * scaleUp
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        color = android.graphics.Color.rgb(
                            (opts.colorRgb shr 16) and 0xFF,
                            (opts.colorRgb shr 8) and 0xFF,
                            opts.colorRgb and 0xFF
                        )
                        alpha = (opts.opacity.coerceIn(0.05f, 1f) * 255).toInt()
                    }
                    // v0.1.358 (M2): a long Tamil text at a big
                    // size overflowed the 4000px bitmap cap and
                    // was clipped mid-word. Shrink the paint so
                    // the whole rotated text fits the bitmap —
                    // smaller, never cut.
                    val rad0 = Math.toRadians(opts.rotationDeg.toDouble())
                    val cos0 = kotlin.math.abs(kotlin.math.cos(rad0)).toFloat()
                    val sin0 = kotlin.math.abs(kotlin.math.sin(rad0)).toFloat()
                    run {
                        val w0 = paint.measureText(text)
                        val fm0 = paint.fontMetrics
                        val h0 = fm0.descent - fm0.ascent
                        val needW = w0 * cos0 + h0 * sin0
                        val needH = w0 * sin0 + h0 * cos0
                        val fit = minOf(4000f / needW, 4000f / needH)
                        if (fit < 1f && fit > 0f) {
                            paint.textSize = paint.textSize * fit
                        }
                    }
                    val textPx = paint.measureText(text)
                    val fm = paint.fontMetrics
                    val textHPx = fm.descent - fm.ascent
                    val rad = rad0
                    val cosA = cos0
                    val sinA = sin0
                    val bmpW = (textPx * cosA + textHPx * sinA).toInt()
                        .coerceIn(1, 4000)
                    val bmpH = (textPx * sinA + textHPx * cosA).toInt()
                        .coerceIn(1, 4000)
                    val bmp = Bitmap.createBitmap(
                        bmpW, bmpH, Bitmap.Config.ARGB_8888
                    )
                    val canvas = android.graphics.Canvas(bmp)
                    canvas.translate(bmpW / 2f, bmpH / 2f)
                    // PDF rotation is counter-clockwise in
                    // display space; canvas rotation is
                    // clockwise-positive, so negate.
                    canvas.rotate(-opts.rotationDeg)
                    canvas.drawText(
                        text, -textPx / 2f,
                        -(fm.ascent + fm.descent) / 2f, paint
                    )
                    wmImage = LosslessFactory.createFromImage(doc, bmp)
                    wmWPt = bmpW / scaleUp
                    wmHPt = bmpH / scaleUp
                    try { bmp.recycle() } catch (_: Throwable) { }
                }
                val r = (opts.colorRgb shr 16) and 0xFF
                val g = (opts.colorRgb shr 8) and 0xFF
                val bl = opts.colorRgb and 0xFF
                for (index in 0 until total) {
                    val pageNum = index + 1
                    if (pageNum < opts.fromPage || pageNum > to) continue
                    try {
                        val page = doc.getPage(index)
                        val box = page.cropBox
                        val textW = if (wmImage != null) wmWPt
                            else font.getStringWidth(text) / 1000f * size
                        val effH = if (wmImage != null) wmHPt else size
                        // Rotation-aware (v0.1.260, audit M-P8):
                        // the stamp used to be placed in unrotated
                        // cropBox space, so on a 90°/270° page it
                        // landed rotated/misplaced. Work in DISPLAY
                        // coords (as the user sees the page) and
                        // convert to PDF coords — the same conversion
                        // pageNumbers already uses.
                        val rot = ((page.rotation % 360) + 360) % 360
                        val dispW = if (rot == 90 || rot == 270) box.height else box.width
                        val dispH = if (rot == 90 || rot == 270) box.width else box.height
                        val margin = 36f
                        // v0.1.358 (M2): fit the whole stamp
                        // inside this page (rotated bbox vs page
                        // minus margins) — a large text used to
                        // run off the page edge. Normal sizes
                        // are untouched (fitScale == 1).
                        val fitScale = run {
                            val radF = Math.toRadians(opts.rotationDeg.toDouble())
                            val cosF = kotlin.math.abs(kotlin.math.cos(radF)).toFloat()
                            val sinF = kotlin.math.abs(kotlin.math.sin(radF)).toFloat()
                            val rawW = if (wmImage != null) wmWPt else textW
                            val rawH = if (wmImage != null) wmHPt else size
                            val bboxW = rawW * cosF + rawH * sinF
                            val bboxH = rawW * sinF + rawH * cosF
                            val availW = (dispW - 2 * margin).coerceAtLeast(10f)
                            val availH = (dispH - 2 * margin).coerceAtLeast(10f)
                            // Corner positions anchor at an edge,
                            // so only centre positions get the
                            // full avail box; corners get avail
                            // too (conservative, still on-page).
                            minOf(1f, availW / bboxW.coerceAtLeast(1f),
                                availH / bboxH.coerceAtLeast(1f))
                        }
                        val effTextW = textW * fitScale
                        val effH2 = effH * fitScale
                        val effSize = size * fitScale
                        // Wanted centre in DISPLAY coords (from the
                        // top-left of the page as the user sees it).
                        val dcx = when (opts.position) {
                            4, 6 -> margin + effTextW / 2f
                            5, 7 -> dispW - margin - effTextW / 2f
                            else -> dispW / 2f
                        }.coerceIn(0f, dispW)
                        val dcy = when (opts.position) {
                            2 -> margin + effH2 / 2f
                            3 -> dispH - margin - effH2 / 2f
                            4, 5 -> margin + effH2 / 2f
                            6, 7 -> dispH - margin - effH2 / 2f
                            else -> dispH / 2f
                        }.coerceIn(0f, dispH)
                        // Display centre -> PDF user-space point.
                        val cx: Float
                        val cy: Float
                        when (rot) {
                            90 -> { cx = box.lowerLeftX + (dispH - dcy); cy = box.lowerLeftY + dcx }
                            180 -> { cx = box.lowerLeftX + (dispW - dcx); cy = box.lowerLeftY + dcy }
                            270 -> { cx = box.lowerLeftX + dcy; cy = box.lowerLeftY + (dispW - dcx) }
                            else -> { cx = box.lowerLeftX + dcx; cy = box.lowerLeftY + (dispH - dcy) }
                        }
                        // Text matrix angle in PDF space: the viewer
                        // adds the page rotation on top, so subtract
                        // it here to land at the wanted visual angle.
                        val pdfAngle = Math.toRadians((opts.rotationDeg - rot).toDouble())
                        val pdfCos = kotlin.math.cos(pdfAngle).toFloat()
                        val pdfSin = kotlin.math.sin(pdfAngle).toFloat()
                        // Text origin = centre moved back half the width
                        // along the rotated text direction, so the text is
                        // centred on (cx, cy) whatever the rotation is.
                        val ox = cx - (effTextW / 2f) * pdfCos
                        val oy = cy - (effTextW / 2f) * pdfSin
                        if (wmImage != null) {
                            // Stamp the rendered text centred on
                            // (dcx, dcy) in display coords.
                            stampImageAtDisplayRect(
                                doc, page, wmImage, dispW, dispH,
                                dcx - effTextW / 2f,
                                dispH - (dcy + effH2 / 2f),
                                effTextW, effH2
                            )
                            stamped++
                            continue
                        }
                        PDPageContentStream(
                            doc, page,
                            PDPageContentStream.AppendMode.APPEND, true, true
                        ).use { content ->
                            val gs = PDExtendedGraphicsState()
                            gs.nonStrokingAlphaConstant = opts.opacity.coerceIn(0.05f, 1f)
                            content.setGraphicsStateParameters(gs)
                            content.setNonStrokingColor(r, g, bl)
                            content.beginText()
                            content.setFont(font, effSize)
                            content.setTextMatrix(
                                Matrix.getRotateInstance(pdfAngle, ox, oy)
                            )
                            content.showText(text)
                            content.endText()
                        }
                        stamped++
                    } catch (_: Throwable) {
                        // One bad page must not kill the whole file
                        // (v0.1.193: was missing — a single bad page
                        // made the entire watermark fail).
                    }
                }
                if (stamped > 0) doc.save(output)
            }
            // (P-M8): the real count — 0 unless a stamped file
            // actually exists, so the UI never claims pages that
            // were never stamped.
            if (stamped > 0 && output.exists() && output.length() > 0) stamped else 0
        } catch (_: Throwable) {
            0
        }
    }


    /**
     * Page Numbers: stamp "Page X of Y" at the bottom centre of
     * every page. Returns true on success.
     */
    /**
     * Page Numbers (v0.1.153, Fix #24 — rewritten).
     * ROOT CAUSE of "suthama work aagala": the old version stamped
     * from the page's mediaBox with newLineAtOffset, ignoring the
     * cropBox AND the page rotation. On PDFs whose cropBox is offset
     * or whose pages carry rotation (very common for scanned / phone
     * PDFs), the number landed OUTSIDE the visible area — the file
     * saved fine, but the user saw nothing. This version positions
     * from the cropBox, converts the wanted visual position into PDF
     * coordinates for the page's rotation, draws the text upright
     * (text matrix counter-rotated), isolates per-page failures, and
     * returns false unless the output file exists and is non-empty.
     */
    data class PageNumberOptions(
        val format: Int = 2, // 0 = "1", 1 = "Page 1", 2 = "Page 1 of 10"
        val position: Int = 4, // 0 TL, 1 TC, 2 TR, 3 BL, 4 BC, 5 BR
        val fontSizePt: Float = 12f,
        val colorRgb: Int = 0x111827,
        val skipCover: Boolean = false,
        val startNumber: Int = 1,
        val fromPage: Int = 1,
        val toPage: Int = Int.MAX_VALUE
    )

    fun pageNumbers(
        input: File, output: File,
        opts: PageNumberOptions = PageNumberOptions()
    ): Boolean {
        return try {
            var stamped = 0
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                val to = minOf(opts.toPage, total)
                for (index in 0 until total) {
                    val pageNum = index + 1
                    if (pageNum < opts.fromPage || pageNum > to) continue
                    if (opts.skipCover && pageNum == 1) continue
                    val displayNum = opts.startNumber + (pageNum - 1)
                    // v0.1.364: the "of Y" total carries the same
                    // start offset — start 5 on a 10-page PDF is
                    // "Page 5 of 14" … "Page 14 of 14", never
                    // "Page 14 of 10".
                    val displayTotal = opts.startNumber + total - 1
                    val label = when (opts.format) {
                        0 -> "$displayNum"
                        1 -> "Page $displayNum"
                        else -> "Page $displayNum of $displayTotal"
                    }
                    try {
                        val page = doc.getPage(index)
                        val crop = page.cropBox
                        val rot = ((page.rotation % 360) + 360) % 360
                        val w = crop.width
                        val h = crop.height
                        // Visual (display) size after rotation.
                        val dispW = if (rot == 90 || rot == 270) h else w
                        val dispH = if (rot == 90 || rot == 270) w else h
                        val font = PDType1Font.HELVETICA
                        val size = opts.fontSizePt
                        val textW = font.getStringWidth(label) / 1000f * size
                        val margin = 24f
                        // Wanted visual point of the label's LEFT edge,
                        // measured from the top-left of the displayed page.
                        val dx = when (opts.position % 3) {
                            0 -> margin
                            1 -> (dispW - textW) / 2f
                            else -> dispW - margin - textW
                        }
                        val dy = if (opts.position < 3) margin + size else dispH - margin
                        // Convert display point -> PDF user-space point.
                        val pdfX: Float
                        val pdfY: Float
                        when (rot) {
                            90 -> { pdfX = crop.lowerLeftX + (dispH - dy); pdfY = crop.lowerLeftY + dx }
                            180 -> { pdfX = crop.lowerLeftX + (dispW - dx - textW); pdfY = crop.lowerLeftY + dy }
                            270 -> { pdfX = crop.lowerLeftX + dy; pdfY = crop.lowerLeftY + (dispW - dx - textW) }
                            else -> { pdfX = crop.lowerLeftX + dx; pdfY = crop.lowerLeftY + (dispH - dy) }
                        }
                        PDPageContentStream(
                            doc, page,
                            PDPageContentStream.AppendMode.APPEND, true, true
                        ).use { content ->
                            content.beginText()
                            content.setFont(font, size)
                            val r = (opts.colorRgb shr 16) and 0xFF
                            val g = (opts.colorRgb shr 8) and 0xFF
                            val bl = opts.colorRgb and 0xFF
                            content.setNonStrokingColor(r, g, bl)
                            // Counter-rotate so the text reads upright
                            // after the viewer applies the page rotation.
                            content.setTextMatrix(
                                Matrix.getRotateInstance(
                                    Math.toRadians((-rot).toDouble()),
                                    pdfX, pdfY
                                )
                            )
                            content.showText(label)
                            content.endText()
                        }
                        stamped++
                    } catch (_: Throwable) {
                        // One bad page must not kill the whole file.
                    }
                }
                if (stamped > 0) doc.save(output)
            }
            stamped > 0 && output.exists() && output.length() > 0
        } catch (_: Throwable) {
            false
        }
    }


    /**
     * Delete Pages: remove the given 1-based [pages] from the PDF.
     * Returns the number of pages removed, or -1 on failure.
     */
    fun deletePages(input: File, output: File, pages: Set<Int>): Int {
        // (v0.1.260, audit L-P12): an empty set deletes nothing —
        // return without loading the document or saving a full copy.
        if (pages.isEmpty()) return 0
        return try {
            var removed = 0
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                // Remove from the end so earlier indexes stay valid.
                val sorted = pages.filter { it in 1..total }.sortedDescending()
                // v0.1.358 (L2): deleting every page cannot
                // produce a valid PDF — fail honestly.
                if (sorted.size >= total) return -1
                for (pageNum in sorted) {
                    doc.removePage(pageNum - 1)
                    removed++
                }
                doc.save(output)
            }
            // v0.1.358 (L2): verify real output.
            if (removed > 0 && output.exists() && output.length() > 0L) {
                removed
            } else -1
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * Extract Pages: keep only the given 1-based [pages] in a new PDF.
     * Returns the number of pages kept, or -1 on failure.
     */
    fun extractPages(input: File, output: File, pages: Set<Int>): Int {
        return try {
            var kept = 0
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                val keep = pages.filter { it in 1..total }.sorted()
                if (keep.isEmpty()) return -1
                // Remove every page NOT in the keep list, from the end.
                for (pageNum in total downTo 1) {
                    if (pageNum !in keep) doc.removePage(pageNum - 1)
                }
                kept = keep.size
                doc.save(output)
            }
            if (kept > 0 && output.exists() && output.length() > 0L) kept else -1
        } catch (_: Throwable) {
            -1
        }
    }

    /** v0.1.353 (big-PDF lag fix): extract many CONTIGUOUS
     *  page ranges from ONE document parse. Split used to call
     *  extractPages per range — a full parse + page-removal
     *  pass per part (78 parses splitting 390 pages every 5).
     *  Here the Splitter engine split() already trusts cuts
     *  each range from the same parsed document; each part is
     *  saved and closed before the next. Returns one Boolean
     *  per requested (output, firstPage1Based, lastPage1Based)
     *  in order; a failed part deletes its partial file and
     *  the rest still run (partial-split honesty preserved).
     *  [isCancelled] is checked between parts. */
    fun extractRangesBatch(
        input: File,
        parts: List<Triple<File, Int, Int>>,
        isCancelled: (() -> Boolean)? = null
    ): List<Boolean> {
        val results = MutableList(parts.size) { false }
        if (parts.isEmpty()) return results
        try {
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                for ((i, part) in parts.withIndex()) {
                    if (isCancelled?.invoke() == true) break
                    val (out, first, rawLast) = part
                    // v0.1.356 (H1): clamp the range end to the
                    // real last page (1-999 on a 390-page PDF =
                    // 1-390); a start beyond the end is invalid.
                    val last = minOf(rawLast, total)
                    if (first < 1 || first > total || first > last) continue
                    try {
                        val splitter =
                            com.tom_roush.pdfbox.multipdf.Splitter()
                        splitter.setStartPage(first)
                        splitter.setEndPage(last)
                        // v0.1.356 (H1 ROOT CAUSE): Splitter's
                        // default splitAtPage is 1 — it cuts
                        // EVERY page into its own document, so a
                        // multi-page range returned N documents,
                        // cut.size != 1 rejected them all and the
                        // part failed (single pages worked).
                        // One part = the whole range.
                        splitter.setSplitAtPage(last - first + 1)
                        val cut = splitter.split(doc)
                        if (cut.size != 1) {
                            for (d in cut) try { d.close() } catch (_: Throwable) { }
                            continue
                        }
                        cut[0].use { it.save(out) }
                        results[i] = out.exists() && out.length() > 0L
                        if (!results[i]) try { out.delete() } catch (_: Throwable) { }
                    } catch (_: Throwable) {
                        try { out.delete() } catch (_: Throwable) { }
                    }
                }
            }
        } catch (_: Throwable) {
            // Whole-document failure: every part reports false,
            // exactly like extractPages failing per part.
        }
        return results
    }

    /**
     * Extract Images: save every embedded image to [outputDir] as
     * PNG or JPEG (matching its stored format). Returns the created
     * files. Also walks nested Form XObjects. Returns NULL when the
     * PDF itself could not be read (P-M12) — a corrupt/locked file
     * is not "no images found"; a genuinely image-free PDF returns
     * an empty list.
     */
    fun extractImages(
        input: File, outputDir: File,
        // v0.1.353: stop between pages when the user leaves,
        // instead of decoding every image of a 390-page PDF
        // for a screen that is already gone.
        isCancelled: (() -> Boolean)? = null
    ): List<File>? {
        val created = mutableListOf<File>()
        // Identity keys of images already extracted (v0.1.260,
        // audit M-P12): a logo repeated on every page is one
        // stored stream — extract it once, not once per page.
        val seen = mutableSetOf<String>()
        try {
            loadMixed(input).use { doc ->
                var index = 1
                for (page in doc.pages) {
                    if (isCancelled?.invoke() == true) return created
                    index = extractImagesFromResources(
                        page.resources, outputDir, index, created, seen
                    )
                }
            }
        } catch (_: Throwable) {
            return null
        }
        return created
    }

    private fun extractImagesFromResources(
        resources: PDResources?,
        outputDir: File,
        startIndex: Int,
        created: MutableList<File>,
        seen: MutableSet<String>,
        // (L-7): same cycle guard as downscaleImages — visited
        // form dictionaries on THIS call, by object identity.
        visited: MutableSet<COSDictionary> = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<COSDictionary, Boolean>()
        )
    ): Int {
        if (resources == null) return startIndex
        if (!visited.add(resources.cosObject)) return startIndex
        var index = startIndex
        val names = resources.xObjectNames?.toList() ?: return index
        for (name in names) {
            val xObject = try {
                resources.getXObject(name)
            } catch (_: Throwable) {
                continue
            } ?: continue
            when (xObject) {
                is PDImageXObject -> {
                    try {
                        // Dedupe (v0.1.260, audit M-P12): the same
                        // embedded image has one stored stream, so
                        // identical bytes hash identically — skip
                        // repeats. A null key means the identity
                        // could not be read; extract it (safe).
                        val key = try {
                            imageIdentityKey(xObject.cosStream)
                        } catch (_: Throwable) {
                            null
                        }
                        // v0.1.364: only CHECK here — the key is
                        // marked seen after a successful write
                        // below, so a failed first copy does not
                        // suppress a later identical image.
                        if (key != null && key in seen) continue
                        val suffix = try {
                            xObject.suffix?.lowercase() ?: "png"
                        } catch (_: Throwable) {
                            "png"
                        }
                        val ext = if (suffix == "jpg" || suffix == "jpeg") "jpg" else "png"
                        val out = File(outputDir, "femilaa_image_$index.$ext")
                        val bitmap = xObject.image ?: continue
                        // v0.1.358 (M7): an empty/corrupt image
                        // must not appear as a success.
                        if (bitmap.width <= 0 || bitmap.height <= 0) {
                            try { bitmap.recycle() } catch (_: Throwable) { }
                            continue
                        }
                        var wroteOk = false
                        try {
                            val stream = java.io.FileOutputStream(out)
                            stream.use {
                                wroteOk = bitmap.compress(
                                    if (ext == "jpg") Bitmap.CompressFormat.JPEG
                                    else Bitmap.CompressFormat.PNG,
                                    90, it
                                )
                            }
                        } finally {
                            // Recycle even when compress throws
                            // (v0.1.260, audit M-P12) — the decoded
                            // bitmap leaked on every image before.
                            try { bitmap.recycle() } catch (_: Throwable) { }
                        }
                        if (!wroteOk || !out.exists() || out.length() <= 0L) {
                            try { out.delete() } catch (_: Throwable) { }
                            continue
                        }
                        created.add(out)
                        if (key != null) seen.add(key)
                        index++
                    } catch (_: Throwable) {
                        continue
                    }
                }
                is PDFormXObject -> index = extractImagesFromResources(
                    xObject.resources, outputDir, index, created, seen, visited
                )
            }
        }
        return index
    }

    /**
     * Parse a page selection like "1,3,5-7" into a set of 1-based
     * page numbers. Returns null if the text is empty or invalid.
     */
    fun parsePageSelection(text: String): Set<Int>? {
        val result = mutableSetOf<Int>()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        for (part in trimmed.split(",")) {
            val p = part.trim()
            if (p.isEmpty()) return null
            if (p.contains("-")) {
                val bounds = p.split("-")
                if (bounds.size != 2) return null
                val start = bounds[0].trim().toIntOrNull() ?: return null
                val end = bounds[1].trim().toIntOrNull() ?: return null
                if (start < 1 || end < start) return null
                for (n in start..end) result.add(n)
            } else {
                val n = p.toIntOrNull() ?: return null
                if (n < 1) return null
                result.add(n)
            }
        }
        return if (result.isEmpty()) null else result
    }

    /**
     * PDF to JPG: render every page to a JPG image at [dpi] (default
     * 150). Returns the list of image files created, or an empty
     * list on failure. Files are named <base>_page1.jpg, etc.
     */
    fun pdfToJpg(
        input: File, outputDir: File, dpi: Float = 150f,
        // v0.1.353 (big-PDF): real page progress + cancel
        // between pages — 390 pages at 300 DPI used to run
        // silent and unstoppable until every page was done.
        onProgress: ((page: Int, totalPages: Int) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): List<File> {
        val created = mutableListOf<File>()
        return try {
            if (!outputDir.exists()) outputDir.mkdirs()
            loadMixed(input).use { doc ->
                val renderer = PDFRenderer(doc)
                val base = input.nameWithoutExtension
                for (page in 0 until doc.numberOfPages) {
                    if (isCancelled?.invoke() == true) break
                    try { onProgress?.invoke(page + 1, doc.numberOfPages) }
                    catch (_: Throwable) { }
                    // v0.1.356: cap rendered pixels — a huge
                    // page (A0 / long banner) at 300 DPI OOMed.
                    // Normal pages render at the exact DPI.
                    val pageBox = doc.getPage(page).cropBox
                    val rotP = ((doc.getPage(page).rotation % 360) + 360) % 360
                    val dispWPt = if (rotP == 90 || rotP == 270) pageBox.height else pageBox.width
                    val dispHPt = if (rotP == 90 || rotP == 270) pageBox.width else pageBox.height
                    var useDpi = dpi
                    val pxW = dispWPt / 72f * dpi
                    val pxH = dispHPt / 72f * dpi
                    val maxPx = 24_000_000f
                    if (pxW * pxH > maxPx && pxW > 0 && pxH > 0) {
                        useDpi = dpi * kotlin.math.sqrt(maxPx / (pxW * pxH))
                    }
                    // v0.1.358 (M3, guard only — render
                    // params untouched): one bad page is
                    // skipped, remaining pages still run.
                    val bitmap = try {
                        renderer.renderImageWithDPI(page, useDpi)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    var out: File? = null
                    try {
                        out = File(outputDir, "${base}_page${page + 1}.jpg")
                        val wrote = FileOutputStream(out).use { stream ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                        }
                        // v0.1.356: an empty/failed JPG was
                        // reported as success.
                        if (!wrote || out.length() == 0L) {
                            throw java.io.IOException("empty jpg")
                        }
                        created.add(out)
                    } catch (e: Throwable) {
                        // A failed page leaves a partial JPG —
                        // delete it and CONTINUE with the next
                        // page (v0.1.358 M3; was: throw, so one
                        // bad page stopped every remaining page).
                        try { out?.delete() } catch (_: Throwable) { }
                    } finally {
                        // Recycle even when compress throws (v0.1.260,
                        // audit M-P10) — the old code only recycled
                        // after a successful compress.
                        try { bitmap.recycle() } catch (_: Throwable) { }
                    }
                }
            }
            created
        } catch (_: Throwable) {
            created
        }
    }

    /**
     * True if [input] is a password-locked PDF (v0.1.260, audit
     * L-P10): loading it without a password throws
     * InvalidPasswordException. A corrupt or unreadable file
     * returns false — the caller reports its own failure for
     * those, so "locked" is never claimed on a guess.
     */
    fun isLocked(input: File): Boolean {
        return try {
            loadMixed(input).use { false }
        } catch (e: InvalidPasswordException) {
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Protect PDF: lock the PDF with a user [password]. Anyone
     * opening it must type the password. Returns true on success.
     */
    fun protect(input: File, output: File, password: String): Boolean {
        return try {
            loadMixed(input).use { doc ->
                val permission = AccessPermission()
                val policy = StandardProtectionPolicy(password, password, permission)
                // (P-M5): 256-bit selects AES-256 in PDFBox 2.x.
                // 128-bit is RC4-128, not AES — the feature is
                // described as AES, so use the AES key length.
                // Phone-verify: open the protected file in an
                // external viewer with the password.
                policy.encryptionKeyLength = 256
                doc.protect(policy)
                doc.save(output)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Unlock PDF: remove the password from a locked PDF. The caller
     * must supply the current [password]. Returns true on success.
     */
    fun unlock(input: File, output: File, password: String): Boolean {
        return try {
            loadMixedPassword(input, password).use { doc ->
                // Saving without a policy strips the protection.
                doc.isAllSecurityToBeRemoved = true
                doc.save(output)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Organize PDF: reorder the pages. [order] is a list of 1-based
     * page numbers in the new order, e.g. [3, 1, 2] puts page 3
     * first. Must list every page exactly once. Returns true on
     * success.
     */
    fun organize(input: File, output: File, order: List<Int>): Boolean {
        return try {
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                if (order.size != total) return false
                if (order.toSet().size != total) return false
                if (order.any { it < 1 || it > total }) return false
                val pages = (0 until total).map { doc.getPage(it) }
                // v0.1.354 (big-PDF ensure): mixed temp-file
                // storage for the rebuilt document too.
                val newDocSetting = MemoryUsageSetting.setupMixed(
                    16L * 1024L * 1024L
                )
                output.parentFile?.let { dir ->
                    try {
                        newDocSetting.setTempDir(dir)
                    } catch (_: Throwable) { }
                }
                val newDoc = PDDocument(newDocSetting)
                try {
                    for (n in order) {
                        newDoc.importPage(pages[n - 1])
                    }
                    newDoc.save(output)
                } finally {
                    newDoc.close()
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Repair PDF: load with PDFBox's lenient parser (it recovers
     * broken xref tables in most cases) and re-save a clean copy
     * with a rebuilt xref. Fixes xref/structure damage in roughly
     * 50-70% of won't-open PDFs; a file whose content itself is
     * destroyed cannot be repaired. Returns true on success.
     */
    fun repair(input: File, output: File): Boolean {
        return try {
            loadMixed(input).use { doc ->
                doc.save(output)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Draw an imported page [form] so its VISIBLE (cropBox)
     *  area lands exactly in the displayed rect
     *  [0, dispW] x [0, dispH] of the caller's current transform
     *  (v0.1.364, M3). LayerUtility's own form matrix offsets a
     *  cropped page by (mediaBox origin - cropBox origin) and,
     *  for 90/270 pages, anisotropically scales the rotated
     *  content back into the unrotated box — cropped pages came
     *  out shifted/clipped and rotated pages distorted in
     *  Organize/Resize. So the form matrix is reset to identity
     *  (BBox stays the cropBox, clipping to the visible area)
     *  and the crop-origin + rotation mapping is applied here:
     *  translate to the displayed rect, counter-rotate by the
     *  source rotation, then shift the crop origin to (0,0).
     *  Caller owns saveGraphicsState/restoreGraphicsState and
     *  any outer centre/scale/user-rotation transform. A normal
     *  uncropped unrotated page maps identically to before. */
    private fun drawImportedPageForm(
        cs: PDPageContentStream,
        form: PDFormXObject,
        crop: PDRectangle,
        srcRot: Int
    ) {
        form.setMatrix(AffineTransform())
        // Fresh rectangle: never share the source page's COS array.
        form.setBBox(
            PDRectangle(
                crop.lowerLeftX, crop.lowerLeftY, crop.width, crop.height
            )
        )
        val w = crop.width
        val h = crop.height
        when (srcRot) {
            90 -> cs.transform(Matrix.getTranslateInstance(0f, w))
            180 -> cs.transform(Matrix.getTranslateInstance(w, h))
            270 -> cs.transform(Matrix.getTranslateInstance(h, 0f))
        }
        if (srcRot != 0) {
            cs.transform(
                Matrix.getRotateInstance(
                    Math.toRadians((-srcRot).toDouble()), 0f, 0f
                )
            )
        }
        if (crop.lowerLeftX != 0f || crop.lowerLeftY != 0f) {
            cs.transform(
                Matrix.getTranslateInstance(
                    -crop.lowerLeftX, -crop.lowerLeftY
                )
            )
        }
        cs.drawForm(form)
    }

    /**
     * Resize Pages: rebuild every page at [target] size, scaling
     * the original page content to fit (centred, aspect kept).
     * Vector and text content stays vector — nothing is rasterised.
     * [fit] = true scales to fit the new size (default). When
     * false the content is never enlarged — pages are placed at
     * their original size, centred, and only shrunk if they do
     * not fit (v0.1.152 "Keep size" option).
     * Returns true on success.
     */
    fun resizePages(input: File, output: File, target: PDRectangle, fit: Boolean = true): Boolean {
        return try {
            loadMixed(input).use { src ->
                // v0.1.354 (big-PDF ensure): mixed temp-file
                // storage for the resized document too.
                val dstSetting = MemoryUsageSetting.setupMixed(
                    16L * 1024L * 1024L
                )
                output.parentFile?.let { dir ->
                    try {
                        dstSetting.setTempDir(dir)
                    } catch (_: Throwable) { }
                }
                PDDocument(dstSetting).use { dst ->
                    val layer = LayerUtility(dst)
                    for (page in src.pages) {
                        // v0.1.358 (M8): visible size is the
                        // cropBox — a cropped page sized/centred
                        // from mediaBox came out wrong size /
                        // off-centre. Equal boxes = unchanged.
                        val srcBox = page.cropBox
                        // Rotation-aware (v0.1.260, audit M-P8):
                        // fit by the DISPLAYED size — swapped for
                        // 90°/270° — not the raw mediaBox, or a
                        // rotated page overflows the target. The
                        // form itself is placed by
                        // drawImportedPageForm (v0.1.364, M3),
                        // which maps the cropBox exactly into
                        // that displayed rect.
                        val rot = ((page.rotation % 360) + 360) % 360
                        val dispW = if (rot == 90 || rot == 270) srcBox.height else srcBox.width
                        val dispH = if (rot == 90 || rot == 270) srcBox.width else srcBox.height
                        val form = layer.importPageAsForm(src, page)
                        val newPage = PDPage(target)
                        dst.addPage(newPage)
                        val fitScale = minOf(
                            target.width / dispW,
                            target.height / dispH
                        )
                        val scale = if (fit) fitScale else minOf(fitScale, 1f)
                        val w = dispW * scale
                        val h = dispH * scale
                        val x = (target.width - w) / 2f
                        val y = (target.height - h) / 2f
                        PDPageContentStream(dst, newPage).use { cs ->
                            cs.saveGraphicsState()
                            cs.transform(Matrix.getTranslateInstance(x, y))
                            cs.transform(Matrix.getScaleInstance(scale, scale))
                            // v0.1.364 (M3): crop origin +
                            // rotation handled inside, for
                            // every rotation — the visible
                            // area centres exactly.
                            drawImportedPageForm(cs, form, srcBox, rot)
                            cs.restoreGraphicsState()
                        }
                    }
                    dst.save(output)
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Page info for the Sign screen: (pageCount, widthPt, heightPt)
     * of [pageIndex] (0-based), or null if the file won't open.
     * Width/height are the DISPLAYED size (v0.1.260, audit M-P8):
     * PDFRenderer renders pages rotation-applied, so a 90°/270°
     * rotated page shows W/H swapped — Sign, the Page Numbers
     * paper and the Resize preview all need the displayed size,
     * not the raw mediaBox. */
    fun pageInfo(input: File, pageIndex: Int): Triple<Int, Float, Float>? {
        return try {
            loadMixed(input).use { doc ->
                val total = doc.numberOfPages
                if (pageIndex !in 0 until total) return null
                val page = doc.getPage(pageIndex)
                // (H-7): the DISPLAYED size comes from the cropBox
                // — the visible area the renderer shows and the Sign
                // UI works in — not the mediaBox. Watermark / Page
                // Numbers already use cropBox; Sign stamped from a
                // mediaBox size but a cropBox origin, so the two
                // disagreed whenever cropBox != mediaBox. When they
                // are equal (the common case) this is identical.
                val box = page.cropBox
                val rot = ((page.rotation % 360) + 360) % 360
                val w = if (rot == 90 || rot == 270) box.height else box.width
                val h = if (rot == 90 || rot == 270) box.width else box.height
                Triple(total, w, h)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Sign PDF: draw the [signaturePng] (transparent PNG from the
     * signature pad) onto page [pageIndex] (0-based) at (x, y)
     * DISPLAYED points from the bottom-left corner of the page as
     * the user sees it, sized w x h displayed points. The Sign UI
     * works in displayed points (pageInfo's swapped W/H), so the
     * stamp is converted to PDF coords + counter-rotated exactly
     * like pageNumbers (P-H4) — on a 90°/270° page the old code
     * stamped at raw PDF points and landed in the wrong place,
     * rotated. Returns true on success.
     */
    /** Stamp [img] onto [page] at the DISPLAYED rect (x from
     *  left, y from bottom, w/h in displayed points — the coords
     *  the Sign UI works in). Converts display -> PDF coords the
     *  same way pageNumbers does, and counter-rotates the image
     *  about the rect centre so it lands upright on rotated pages
     *  (P-H4). For an unrotated page this is exactly drawImage at
     *  (x, y, w, h), so existing behaviour is unchanged there. */
    private fun stampImageAtDisplayRect(
        doc: PDDocument, page: PDPage, img: PDImageXObject,
        dispW: Float, dispH: Float, x: Float, yBottom: Float, w: Float, h: Float
    ) {
        val crop = page.cropBox
        val rot = ((page.rotation % 360) + 360) % 360
        // Display rect corners as (dx from left, dy from top).
        val dx0 = x
        val dx1 = x + w
        val dyTop0 = dispH - (yBottom + h) // top edge
        val dyTop1 = dispH - yBottom       // bottom edge
        // Corner -> PDF point, pageNumbers' mapping.
        fun toPdf(dx: Float, dy: Float): Pair<Float, Float> = when (rot) {
            90 -> Pair(crop.lowerLeftX + (dispH - dy), crop.lowerLeftY + dx)
            180 -> Pair(crop.lowerLeftX + (dispW - dx), crop.lowerLeftY + dy)
            270 -> Pair(crop.lowerLeftX + dy, crop.lowerLeftY + (dispW - dx))
            else -> Pair(crop.lowerLeftX + dx, crop.lowerLeftY + (dispH - dy))
        }
        val (ax, ay) = toPdf(dx0, dyTop0)
        val (bx, by) = toPdf(dx1, dyTop1)
        val pdfX = minOf(ax, bx)
        val pdfY = minOf(ay, by)
        val pdfW = kotlin.math.abs(bx - ax)
        val pdfH = kotlin.math.abs(by - ay)
        val cx = pdfX + pdfW / 2f
        val cy = pdfY + pdfH / 2f
        PDPageContentStream(
            doc, page,
            PDPageContentStream.AppendMode.APPEND, true, true
        ).use { cs ->
            cs.saveGraphicsState()
            cs.transform(Matrix.getTranslateInstance(cx, cy))
            // Counter-rotate, exactly like pageNumbers' text
            // matrix (-rot): the viewer adds the page rotation on
            // top, so the stamp lands upright at the wanted rect.
            cs.transform(Matrix.getRotateInstance(Math.toRadians((-rot).toDouble()), 0f, 0f))
            cs.transform(Matrix.getTranslateInstance(-w / 2f, -h / 2f))
            cs.drawImage(img, 0f, 0f, w, h)
            cs.restoreGraphicsState()
        }
    }

    fun signPdf(
        input: File, output: File, signaturePng: File,
        pageIndex: Int, x: Float, y: Float, w: Float, h: Float
    ): Boolean {
        return try {
            if (w <= 0f || h <= 0f) return false
            val bitmap = BitmapFactory.decodeFile(signaturePng.absolutePath)
                ?: return false
            if (bitmap.width <= 0 || bitmap.height <= 0) {
                try { bitmap.recycle() } catch (_: Throwable) { }
                return false
            }
            try {
                loadMixed(input).use { doc ->
                    val page = doc.getPage(pageIndex)
                    val img = LosslessFactory.createFromImage(doc, bitmap)
                    // (P-H4): (x, y, w, h) are DISPLAYED points —
                    // convert + counter-rotate, like pageNumbers.
                    // (H-7): displayed size from the cropBox, so it
                    // matches the cropBox origin stampImageAtDisplayRect
                    // uses. Identical when cropBox == mediaBox.
                    val box = page.cropBox
                    val rot = ((page.rotation % 360) + 360) % 360
                    val dispW = if (rot == 90 || rot == 270) box.height else box.width
                    val dispH = if (rot == 90 || rot == 270) box.width else box.height
                    stampImageAtDisplayRect(doc, page, img, dispW, dispH, x, y, w, h)
                    doc.save(output)
                }
                // v0.1.358 (L2): never report success on a
                // missing/empty output.
                output.exists() && output.length() > 0L
            } finally {
                // (v0.1.260, audit L-P6): the decoded bitmap
                // leaked — the factory copies the pixels
                // synchronously, so it can be recycled once the
                // document is saved (or the factory throws).
                try { bitmap.recycle() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** One placed signature for [signMultiple]: [x]/[y] are
     * DISPLAYED points from the bottom-left corner of [page] as
     * the user sees it (same convention as [signPdf]). */
    data class SignPlacement(
        val bitmap: Bitmap,
        val page: Int,
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float
    )

    /**
     * Sign PDF with MULTIPLE signatures (v0.1.156, Fix #47):
     * stamps every placement in ONE pass — one document load,
     * one save — so adding a second signature costs no extra
     * re-encode. Placements on out-of-range pages are skipped.
     * Returns true on success.
     */
    fun signMultiple(input: File, output: File, placements: List<SignPlacement>): Boolean {
        // (LOW): an empty placement list stamps nothing — that is
        // a failure, not a success. Callers already guard this.
        if (placements.isEmpty()) return false
        return try {
            var stampedCount = 0
            loadMixed(input).use { doc ->
                for (p in placements) {
                    if (p.page !in 0 until doc.numberOfPages) continue
                    if (p.w <= 0f || p.h <= 0f) continue
                    if (p.bitmap.width <= 0 || p.bitmap.height <= 0) continue
                    val page = doc.getPage(p.page)
                    val img = LosslessFactory.createFromImage(doc, p.bitmap)
                    // (P-H4): placements are DISPLAYED points —
                    // convert + counter-rotate, like pageNumbers.
                    // (H-7): displayed size from the cropBox — see
                    // signPdf above. Identical when cropBox == mediaBox.
                    val box = page.cropBox
                    val rot = ((page.rotation % 360) + 360) % 360
                    val dispW = if (rot == 90 || rot == 270) box.height else box.width
                    val dispH = if (rot == 90 || rot == 270) box.width else box.height
                    stampImageAtDisplayRect(doc, page, img, dispW, dispH, p.x, p.y, p.w, p.h)
                    stampedCount++
                }
                // v0.1.358 (L2): all placements invalid =
                // failure, not a silent unchanged copy.
                if (stampedCount == 0) return false
                doc.save(output)
            }
            output.exists() && output.length() > 0L
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * First-page thumbnail (v0.1.150, for the Smart / Lossless
     * preview at the top of the result screens): renders page 0
     * at a DPI chosen so the width is about [maxWidthPx]. Returns
     * the bitmap, or null on failure. Call off the UI thread —
     * rendering a page takes a moment.
     */
    /**
     * Page thumbnail for ANY page (v0.1.153, for Organize / Sign /
     * Delete Pages grids): renders page [pageIndex] (0-based) at a
     * DPI chosen so the width is about [maxWidthPx]. Returns the
     * bitmap, or null on failure. Call off the UI thread.
     */
    fun renderPageThumb(input: File, pageIndex: Int, maxWidthPx: Int): Bitmap? {
        return try {
            loadMixed(input).use { doc ->
                if (pageIndex !in 0 until doc.numberOfPages) return null
                val page = doc.getPage(pageIndex)
                val box = page.mediaBox
                // Rotation-aware (v0.1.260, audit M-P8): the
                // renderer applies the page rotation, so the
                // bitmap's width is the DISPLAYED width — size
                // the DPI from that, not the raw mediaBox.
                val rot = ((page.rotation % 360) + 360) % 360
                val pageW = if (rot == 90 || rot == 270) box.height else box.width
                if (pageW <= 0) return null
                val dpi = (72f * maxWidthPx / pageW).coerceIn(36f, 150f)
                PDFRenderer(doc).renderImageWithDPI(pageIndex, dpi)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * First-page thumbnail (v0.1.150, for the Smart / Lossless
     * preview at the top of the result screens): renders page 0
     * at a DPI chosen so the width is about [maxWidthPx]. Returns
     * the bitmap, or null on failure. Call off the UI thread —
     * rendering a page takes a moment.
     */
    fun renderFirstPageThumb(input: File, maxWidthPx: Int): Bitmap? {
        return renderPageThumb(input, 0, maxWidthPx)
    }

    /**
     * Render EVERY page's thumbnail from ONE document load (P-M2):
     * the Sign strip used to call renderPageThumb per page — one
     * full PDDocument.load per page, 50+ parses for a 50-page PDF.
     * [onThumb] runs on the caller's (worker) thread, in page
     * order; [isCancelled] is checked before each page so the
     * caller can stop early when its screen is gone. The bitmaps
     * are the caller's to track and recycle.
     */
    fun renderPageThumbs(
        input: File, maxWidthPx: Int,
        isCancelled: () -> Boolean,
        onThumb: (Int, Bitmap?) -> Unit
    ) {
        try {
            loadMixed(input).use { doc ->
                val renderer = PDFRenderer(doc)
                for (i in 0 until doc.numberOfPages) {
                    if (isCancelled()) return
                    val bmp = try {
                        val page = doc.getPage(i)
                        val box = page.mediaBox
                        val rot = ((page.rotation % 360) + 360) % 360
                        val pageW = if (rot == 90 || rot == 270) box.height else box.width
                        if (pageW <= 0) {
                            null
                        } else {
                            val dpi = (72f * maxWidthPx / pageW).coerceIn(36f, 150f)
                            renderer.renderImageWithDPI(i, dpi)
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    onThumb(i, bmp)
                }
            }
        } catch (_: Throwable) {
            // Load failed — the caller already shows its screen
            // without thumbnails.
        }
    }

    /** One page reference for rebuildPages: [file], 0-based [page],
     * and a clockwise [rotation] delta (0/90/180/270) to apply. */
    data class PageRef(val file: File, val page: Int, val rotation: Int)

    /**
     * Rebuild a PDF from an ordered list of pages (v0.1.153, for
     * Organize): pages may come from more than one file, may repeat
     * (duplicate), may be omitted (delete), and each may carry its
     * own rotation. Vector/text content stays vector — pages are
     * imported as forms, never rasterised. Returns true on success.
     */
    fun rebuildPages(
        items: List<PageRef>, output: File,
        // v0.1.353 (big-PDF): page progress for the status
        // line — rebuilding 390 pages used to look frozen.
        onProgress: ((page: Int, totalPages: Int) -> Unit)? = null
    ): Boolean {
        return try {
            if (items.isEmpty()) return false
            // v0.1.353: mixed memory + temp storage for the
            // destination and each source (storage only, same
            // rebuilt pages) — a 390-page rebuild no longer
            // holds the whole document in RAM.
            val dstSetting = MemoryUsageSetting.setupMixed(16L * 1024L * 1024L)
            val dstDir = output.parentFile
            if (dstDir != null) try { dstSetting.setTempDir(dstDir) } catch (_: Throwable) { }
            PDDocument(dstSetting).use { dst ->
                val layer = LayerUtility(dst)
                val docs = mutableMapOf<File, PDDocument>()
                try {
                    for ((itemIndex, item) in items.withIndex()) {
                        if (itemIndex % 10 == 0 || itemIndex == items.lastIndex) {
                            try { onProgress?.invoke(itemIndex + 1, items.size) }
                            catch (_: Throwable) { }
                        }
                        val src = docs.getOrPut(item.file) { loadMixed(item.file) }
                        val srcPage = src.getPage(item.page)
                        val box = srcPage.cropBox
                        val rot = ((item.rotation % 360) + 360) % 360
                        // Size the new page from the DISPLAYED
                        // size (swapped for 90/270 source pages);
                        // the user's extra rotation applies on
                        // top of it. The form is placed by
                        // drawImportedPageForm (v0.1.364, M3):
                        // cropBox origin and source rotation map
                        // exactly into the displayed rect, so a
                        // cropped/rotated page is centred, not
                        // shifted, clipped or distorted.
                        val srcRot = ((srcPage.rotation % 360) + 360) % 360
                        val dispW = if (srcRot == 90 || srcRot == 270) box.height else box.width
                        val dispH = if (srcRot == 90 || srcRot == 270) box.width else box.height
                        val newPage = if (rot == 90 || rot == 270) {
                            PDPage(PDRectangle(dispH, dispW))
                        } else {
                            PDPage(PDRectangle(dispW, dispH))
                        }
                        dst.addPage(newPage)
                        val form = layer.importPageAsForm(src, srcPage)
                        PDPageContentStream(dst, newPage).use { cs ->
                            cs.saveGraphicsState()
                            if (rot != 0) {
                                val cx = newPage.mediaBox.width / 2f
                                val cy = newPage.mediaBox.height / 2f
                                cs.transform(Matrix.getTranslateInstance(cx, cy))
                                cs.transform(Matrix.getRotateInstance(Math.toRadians((-rot).toDouble()), 0f, 0f))
                                cs.transform(Matrix.getTranslateInstance(-dispW / 2f, -dispH / 2f))
                            }
                            drawImportedPageForm(cs, form, box, srcRot)
                            cs.restoreGraphicsState()
                        }
                    }
                    dst.save(output)
                } finally {
                    for (d in docs.values) {
                        try { d.close() } catch (_: Throwable) { }
                    }
                }
            }
            output.exists() && output.length() > 0
        } catch (_: Throwable) {
            false
        }
    }

}
