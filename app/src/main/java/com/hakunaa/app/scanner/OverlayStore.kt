package com.hakunaa.app.scanner

import android.graphics.PointF
import com.hakunaa.app.core.CacheManager
import java.io.File

/**
 * The overlays (drawing, signature, text) for a scanned page,
 * kept across Enhance sessions (v0.1.84).
 *
 * The problem it fixes: Enhance runs more than once per page
 * (a thumbnail review with "Continue", then Done with
 * "Finish"), and each run is a NEW activity with empty
 * in-memory overlays. The drawing made in the review was
 * baked into the enhanced file, but the next Enhance loaded
 * the RAW file — so the drawing vanished and the user saw
 * "everything disappear after Continue". Now the overlays
 * live here, keyed by the page's RAW path (which never
 * changes), so every Enhance run loads them on open and
 * writes them back on save. The filter still comes from the
 * raw file exactly once (v0.1.77) — only the overlays persist.
 *
 * Signatures and texts are stored as PNG files (not Bitmaps)
 * so there is no bitmap-lifecycle fight between activities:
 * the file is the source of truth, and each activity decodes
 * it when it needs it.
 *
 * v0.1.364 (M6): the store is now DURABLE with the draft.
 * It used to be memory-only, so process death restored the
 * draft pages (scanner_draft.txt / book_draft.txt in
 * filesDir) but silently lost every sign/text/draw overlay.
 * Now every put/remove/clear also writes overlay_store.txt
 * in filesDir (atomic tmp + rename, like the drafts), and
 * [attach] reloads it on the next process start. The
 * overlay PNGs themselves live under filesDir/overlay_files
 * (see [overlayFile]) — NOT the cache, whose expiry deleted
 * them while a draft still referenced them. Replaced /
 * removed overlay files are deleted once nothing references
 * them, so filesDir does not grow without bound. Clearing
 * the store (save / discard, exactly where the draft is
 * cleared) deletes the persisted file too, so a finished
 * document's overlays can never resurrect onto a new one.
 */
object OverlayStore {

    /** One page's overlays. */
    data class OverlayData(
        /** Freehand strokes (normalized coords). */
        val strokes: List<DrawView.Stroke> = emptyList(),
        /** Signature PNG file paths (v0.1.92: a page can hold
         *  MORE than one signature), parallel to [signatureRects]. */
        val signatureFiles: List<String> = emptyList(),
        /** Signature normalized rects [l, t, r, b], one per file. */
        val signatureRects: List<FloatArray> = emptyList(),
        /** Text PNG file paths (v0.1.107: a page can hold
         *  MORE than one text), parallel to [textRects]. */
        val textFiles: List<String> = emptyList(),
        /** Text normalized rects [l, t, r, b], one per file. */
        val textRects: List<FloatArray> = emptyList()
    )

    private val store = mutableMapOf<String, OverlayData>()
    private var storeFile: File? = null
    private var loaded = false

    /** Bind the store to [filesDir] and restore the persisted
     *  overlays (process-death path). Called from every
     *  scanner screen's onCreate; repeat calls in one process
     *  are no-ops once loaded, and in-memory data (newer than
     *  disk) is never overwritten by a late attach. */
    fun attach(filesDir: File) {
        synchronized(store) {
            storeFile = File(filesDir, "overlay_store.txt")
            if (loaded) return
            loaded = true
            if (store.isNotEmpty()) {
                persistLocked()
                return
            }
            loadLocked()
        }
    }

    /** A fresh overlay PNG file under filesDir (durable with
     *  the draft, never cache-expired). */
    fun overlayFile(filesDir: File, prefix: String): File {
        val dir = File(filesDir, "overlay_files")
        try { dir.mkdirs() } catch (_: Throwable) { }
        return File(dir, "overlay_${prefix}_${System.nanoTime()}.png")
    }

    fun get(rawPath: String): OverlayData? = synchronized(store) {
        store[rawPath]
    }

    fun put(rawPath: String, data: OverlayData) {
        synchronized(store) {
            val old = store[rawPath]
            store[rawPath] = data
            for (path in data.signatureFiles + data.textFiles) {
                try { CacheManager.markInUse(File(path)) } catch (_: Throwable) { }
            }
            if (old != null && old !== data) {
                releaseFilesLocked(old)
            }
            persistLocked()
        }
    }

    fun remove(rawPath: String) {
        synchronized(store) {
            val old = store.remove(rawPath)
            if (old != null) releaseFilesLocked(old)
            persistLocked()
        }
    }

    fun clear() {
        synchronized(store) {
            val all = store.values.toList()
            store.clear()
            for (data in all) releaseFilesLocked(data)
            // The persisted copy dies with the draft.
            try { storeFile?.delete() } catch (_: Throwable) { }
            try {
                storeFile?.let { File(it.parentFile, it.name + ".tmp").delete() }
            } catch (_: Throwable) { }
        }
    }

    /** Unprotect [data]'s overlay files and delete the ones
     *  this store owns (filesDir/overlay_files, or the old
     *  cache overlay_*.png) once no remaining entry
     *  references them — a re-keyed entry (Enhance re-crop
     *  puts the same data under the new path, then removes
     *  the old key) must not lose its files. */
    private fun releaseFilesLocked(data: OverlayData) {
        val stillUsed = HashSet<String>()
        for (entry in store.values) {
            stillUsed.addAll(entry.signatureFiles)
            stillUsed.addAll(entry.textFiles)
        }
        for (path in data.signatureFiles + data.textFiles) {
            if (path in stillUsed) continue
            try { CacheManager.unmarkInUse(File(path)) } catch (_: Throwable) { }
            val file = File(path)
            val owned = file.parentFile?.name == "overlay_files" ||
                file.name.startsWith("overlay_")
            if (owned) {
                try { file.delete() } catch (_: Throwable) { }
            }
        }
    }

    // ---------- durable form (v0.1.364 M6) ----------

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    't' -> out.append('\t')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    else -> out.append(value[i + 1])
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun rectText(rect: FloatArray): String =
        rect.joinToString(",") { it.toString() }

    private fun parseRect(text: String): FloatArray? {
        val parts = text.split(",")
        if (parts.size != 4) return null
        val values = FloatArray(4)
        for (i in 0..3) {
            values[i] = parts[i].toFloatOrNull() ?: return null
        }
        return values
    }

    /** Write the whole store atomically. An empty store
     *  deletes the file (no stale overlays after a clear). */
    private fun persistLocked() {
        val target = storeFile ?: return
        try {
            if (store.isEmpty()) {
                try { target.delete() } catch (_: Throwable) { }
                return
            }
            val text = buildString {
                for ((rawPath, data) in store) {
                    append("PAGE\t").append(escape(rawPath)).append('\n')
                    for (stroke in data.strokes) {
                        append("STROKE\t").append(stroke.color)
                            .append('\t').append(stroke.widthNorm)
                            .append('\t')
                            .append(
                                stroke.points.joinToString(";") {
                                    "${it.x},${it.y}"
                                }
                            )
                            .append('\n')
                    }
                    for ((i, file) in data.signatureFiles.withIndex()) {
                        val rect = data.signatureRects.getOrNull(i)
                            ?: continue
                        append("SIG\t").append(escape(file))
                            .append('\t').append(rectText(rect))
                            .append('\n')
                    }
                    for ((i, file) in data.textFiles.withIndex()) {
                        val rect = data.textRects.getOrNull(i)
                            ?: continue
                        append("TEXT\t").append(escape(file))
                            .append('\t').append(rectText(rect))
                            .append('\n')
                    }
                    append("END\n")
                }
            }
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.writeText(text)
                try { tmp.delete() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            // Persistence is best-effort here: the in-memory
            // store still serves this process exactly as
            // before; a failed write must never break Enhance.
        }
    }

    /** Restore the persisted store. Entries whose overlay
     *  PNG is gone lose that signature/text only — strokes
     *  and the rest still come back. */
    private fun loadLocked() {
        val file = storeFile ?: return
        try {
            if (!file.exists()) return
            var rawPath: String? = null
            var strokes = mutableListOf<DrawView.Stroke>()
            var sigFiles = mutableListOf<String>()
            var sigRects = mutableListOf<FloatArray>()
            var txtFiles = mutableListOf<String>()
            var txtRects = mutableListOf<FloatArray>()
            fun flush() {
                val key = rawPath ?: return
                if (strokes.isNotEmpty() || sigFiles.isNotEmpty() ||
                    txtFiles.isNotEmpty()
                ) {
                    val data = OverlayData(
                        strokes.toList(), sigFiles.toList(),
                        sigRects.toList(), txtFiles.toList(),
                        txtRects.toList()
                    )
                    store[key] = data
                    for (path in data.signatureFiles + data.textFiles) {
                        try {
                            CacheManager.markInUse(File(path))
                        } catch (_: Throwable) { }
                    }
                }
            }
            for (line in file.readLines()) {
                val parts = line.split("\t")
                when (parts.getOrNull(0)) {
                    "PAGE" -> {
                        flush()
                        rawPath = parts.getOrNull(1)?.let { unescape(it) }
                        strokes = mutableListOf()
                        sigFiles = mutableListOf()
                        sigRects = mutableListOf()
                        txtFiles = mutableListOf()
                        txtRects = mutableListOf()
                    }
                    "STROKE" -> {
                        val color = parts.getOrNull(1)?.toIntOrNull()
                        val width = parts.getOrNull(2)?.toFloatOrNull()
                        val pointsText = parts.getOrNull(3)
                        if (color != null && width != null &&
                            !pointsText.isNullOrEmpty()
                        ) {
                            val points = mutableListOf<PointF>()
                            for (pair in pointsText.split(";")) {
                                val xy = pair.split(",")
                                val x = xy.getOrNull(0)?.toFloatOrNull()
                                val y = xy.getOrNull(1)?.toFloatOrNull()
                                if (x != null && y != null) {
                                    points.add(PointF(x, y))
                                }
                            }
                            if (points.size >= 2) {
                                strokes.add(
                                    DrawView.Stroke(points, color, width)
                                )
                            }
                        }
                    }
                    "SIG", "TEXT" -> {
                        val path = parts.getOrNull(1)
                            ?.let { unescape(it) }
                        val rect = parts.getOrNull(2)
                            ?.let { parseRect(it) }
                        if (path != null && rect != null &&
                            File(path).exists()
                        ) {
                            if (parts[0] == "SIG") {
                                sigFiles.add(path)
                                sigRects.add(rect)
                            } else {
                                txtFiles.add(path)
                                txtRects.add(rect)
                            }
                        }
                    }
                    "END" -> {
                        flush()
                        rawPath = null
                    }
                }
            }
            flush()
        } catch (_: Throwable) {
            // A corrupt overlay file must never block the
            // scanner opening; the draft pages still restore.
        }
    }
}
