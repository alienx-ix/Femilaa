package com.hakunaa.app.core

import android.content.Context
import java.io.File
import java.util.Collections

/**
 * Intelligent cache handling for Femilaa (v0.1.249).
 *
 * User 2026-12-03: "Cache a intelligent a handle pananum" + Home Files
 * section with a Cache tab. Every tool writes its result to a temp file
 * in the app cache first (femilaa_*), then the user saves ONE — the rest
 * stay in the cache. Those unsaved results live here until they expire.
 *
 * Rules (professional, user-approved):
 * - Cache auto-clears after a user-chosen time: 5min / 10min / 1hr /
 *   2hr / 5hr / 12hr / 24hr. DEFAULT 5 min.
 * - Expired files are deleted on app start AND when the Cache tab opens
 *   (a cycle — unwanted cache never piles up, everything stays smooth).
 * - App closed? No code runs while fully closed, so the delete happens
 *   on the NEXT app launch — the user never sees expired files and the
 *   storage is reclaimed then. Same visible effect, no background service.
 * - NEVER delete a file the user might still save — only files older
 *   than the chosen time are removed. Restore moves a file to Files.
 * - v0.1.260 (audit H20): the cache is the app's PRIVATE temp area —
 *   EVERYTHING in it is a temp file, so cleaning covers ALL files
 *   (recursive, any name), not just femilaa_* in the root. WhatsApp
 *   picks (wa_pick_), resize intermediates (wa_img_resize_), two-pass
 *   logs, thumbnails, edit/scan/book temps, download temps and the
 *   pdf/ subdir outputs all leaked forever before this. */
object CacheManager {

    private const val PREFS = "femilaa_cache"
    private const val KEY_DURATION_MINS = "duration_mins"

    /** Cache durations the user can pick (minutes). Default is 5. */
    val DURATIONS_MINUTES = listOf(5, 10, 60, 120, 300, 720, 1440)

    fun durationLabel(minutes: Int): String = when (minutes) {
        5 -> "5 min"
        10 -> "10 min"
        60 -> "1 hr"
        120 -> "2 hr"
        300 -> "5 hr"
        720 -> "12 hr"
        1440 -> "24 hr"
        else -> "$minutes min"
    }

    fun getDurationMinutes(context: Context): Int {
        return try {
            val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_DURATION_MINS, 5)
            // v0.1.358 (L4): a corrupt value (0 / negative /
            // unknown) made EVERYTHING expired = mass delete.
            // Unknown values fall back to the longest safe
            // duration, never to instant expiry.
            if (stored in DURATIONS_MINUTES) stored else 1440
        } catch (_: Throwable) {
            1440
        }
    }

    fun setDurationMinutes(context: Context, minutes: Int) {
        if (minutes !in DURATIONS_MINUTES) return
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_DURATION_MINS, minutes).apply()
        } catch (_: Throwable) {
        }
    }

    fun getDurationMs(context: Context): Long =
        getDurationMinutes(context) * 60L * 1000L

    /** v0.1.364 (M12): storage precheck for an encode whose
     *  input is [inputBytes]. Quick / Multi / Rotate go through
     *  VideoCompressor, which had NO early check — a nearly-full
     *  phone encoded for minutes, then failed (or produced a
     *  0-byte output). Need = max(20 MB, min(input/2, 256 MB)),
     *  the same headroom rule runWithProbe already uses, so a
     *  job that could plausibly fit is never blocked. A probe
     *  failure does not block the job; free == 0 (full disk)
     *  fails, matching v0.1.358. */
    fun hasSpaceFor(context: Context, inputBytes: Long): Boolean {
        return try {
            val free = context.cacheDir.usableSpace
            val need = maxOf(
                20L * 1024 * 1024,
                minOf(inputBytes.coerceAtLeast(0L) / 2, 256L * 1024 * 1024)
            )
            free >= need
        } catch (_: Throwable) {
            true
        }
    }

    data class CacheFile(
        val file: File,
        val displayName: String,
        val tool: String,
        val size: Long,
        val lastModified: Long
    )

    /** All files under a directory, including subdirectories. */
    private fun allCacheFiles(dir: File): List<File> {
        val out = mutableListOf<File>()
        val children = try { dir.listFiles() } catch (_: Throwable) { null } ?: return out
        for (child in children) {
            try {
                if (child.isDirectory) out.addAll(allCacheFiles(child))
                else if (child.isFile) out.add(child)
            } catch (_: Throwable) {
            }
        }
        return out
    }

    /** A tool output sitting in the cache — listed in the Cache tab.
     *  v0.1.260 (audit H20): femilaa_* outputs AND wa_* WhatsApp
     *  files (picked file + resize intermediate), anywhere under the
     *  cache dir. Internal-only temps (two-pass logs, thumbnails)
     *  are cleaned but not listed.
     *  v0.1.271 (audit L-F2): a WhatsApp PICK (wa_pick_) is an
     *  input, not a result, and wa_img_resize_ is a pure
     *  intermediate — listing them as restorable results was
     *  noise. They are still CLEANED by cleanExpired (it walks
     *  allCacheFiles directly, not this filter) and the picked
     *  file is still protected mid-job by the in-use registry.
     *  Only femilaa_wa_* results still list for WhatsApp. */
    private fun isCacheFile(file: File): Boolean {
        if (!file.isFile) return false
        val name = file.name
        if (name.startsWith("wa_pick_") || name.startsWith("wa_img_resize_")) return false
        // 2026-12-06 (W-H2): Scanner export PDFs (export_original_ /
        // export_compressed_ / export_extreme_*) are tool outputs too —
        // without this prefix they never listed in the Cache tab and
        // could never be restored, while cleanExpired still deleted
        // them on expiry (and refreshStorage under-reported cache).
        return name.startsWith("femilaa_") || name.startsWith("hakunaa_") || name.startsWith("wa_") ||
            name.startsWith("export_")
    }

    /** Human tool name from a cache filename, e.g. femilaa_multi_… → "Multi".
     *  v0.1.260 (audit M-W3): nearly every PDF / image output fell
     *  through to "Video Tools" — only the video prefixes were
     *  mapped. Every real femilaa_* prefix in the codebase is now
     *  mapped (verified against the filename list), PDF outputs
     *  say so, and "rotated" is disambiguated by extension
     *  (video / image / PDF rotates are three different tools).
     *  Unknown prefixes get the neutral "Femilaa Tools", never a
     *  wrong tool name. */
    fun toolNameFor(fileName: String): String {
        // WhatsApp files carry no femilaa_ prefix (wa_pick_) or
        // carry it as femilaa_wa_* — both are WhatsApp Optimize.
        if (fileName.startsWith("wa_") || fileName.startsWith("femilaa_wa_") || fileName.startsWith("hakunaa_wa_")) {
            return "WhatsApp Optimize"
        }
        val ext = fileName.substringAfterLast(".", "").lowercase()
        // Strip repeated femilaa_ prefixes (M-W1 double-prefixed
        // files are femilaa_femilaa_*) before reading the tool word.
        var rest = fileName
        while (rest.startsWith("femilaa_") || rest.startsWith("hakunaa_")) rest = rest.removePrefix("femilaa_").removePrefix("hakunaa_")
        // "crf28" is the CRF tool — drop trailing digits from the
        // tool word so prefixed numbers don't miss the mapping.
        val tool = rest.substringBefore("_").lowercase().trimEnd { it.isDigit() }
        val isVideo = ext in setOf(
            "mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v",
            "ts", "flv", "wmv", "mpg"
        )
        return when (tool) {
            // 2026-12-06 (W-H2): Scanner export PDFs (export_*.pdf).
            "export" -> "Scanner Export"
            "multi" -> "Multi Compress"
            "smart" -> if (ext == "pdf") "PDF Smart Compress" else "Smart Compress"
            "quick" -> "Quick Compress"
            "adv" -> "Advanced Compress"
            "crf" -> "Video Compress"
            "convert" -> "Convert"
            "converted" -> "Image Convert"
            "rotate", "rotated" -> when {
                ext == "pdf" -> "Rotate PDF"
                isVideo -> "Rotate Video"
                else -> "Rotate Image"
            }
            "audio" -> "Video to Audio"
            "crop" -> if (isVideo) "Video Crop" else "Image Crop"
            "cropped" -> "Image Crop"
            "cutter", "cut", "trim" -> "Cutter"
            "thumb", "frame", "cover" -> "Thumbnail"
            "pdf" -> "Image to PDF"
            "compressed" -> "PDF Compress"
            "merged" -> "PDF Merge"
            "protected" -> "Protect PDF"
            "unlocked" -> "Unlock PDF"
            "signed" -> "Sign PDF"
            "numbered" -> "Page Numbers"
            "watermarked" -> "Watermark"
            "organized" -> "Organize PDF"
            "deleted" -> "Delete Pages"
            "repaired" -> "Repair PDF"
            "split", "page" -> "Split PDF"
            "resized" -> if (ext == "pdf") "Resize PDF" else "Image Resize"
            "clean" -> "Remove Metadata"
            "target" -> "Target Size"
            "fit" -> "Image Fit"
            "hd" -> "Image Tools"
            "webp" -> "Convert to WebP"
            "avif", "heic" -> "Image Convert"
            "dp" -> "DP Edit"
            "edited" -> "Image Edit"
            "image" -> "Extract Images"
            "min" -> "Image Compress"
            else -> "Femilaa Tools"
        }
    }

    /** Clean display name, e.g. femilaa_smart_720p_1701500000.mp4 → "Smart Compress • 720p.mp4".
     *  v0.1.260 (audit M-W2): the old code appended " .$ext" with a
     *  leading space (every row read " .pdf"), and its timestamp
     *  regex only stripped 10+-digit runs, so short numeric
     *  suffixes survived (Multi's nanoTime % 100000 → "multi
     *  12345"). The extension is now glued on with no space, and
     *  any trailing numeric run of 4+ digits (timestamp or nano
     *  suffix) is stripped. Short meaningful numbers survive:
     *  "720p" (3 digits + letter), "200 90" (DPI/quality) and
     *  "split 1-5" are kept, because the strip only fires on a
     *  4+-digit run. */
    private fun displayNameFor(file: File): String {
        val name = file.name
        val ext = name.substringAfterLast(".", "")
        val tool = toolNameFor(name)
        // v0.1.260 (audit H20): WhatsApp files carry no readable
        // name (just a timestamp), so label them by what they are.
        val readable = when {
            name.startsWith("wa_pick_") -> "Picked file"
            name.startsWith("wa_img_resize_") -> "Resized image"
            else -> {
                var rest = name
                // 2026-12-06 (W-H2): strip the export_ prefix too, so
                // "export_original_….pdf" reads "Scanner Export •
                // original.pdf" instead of repeating the tool name.
                while (rest.startsWith("femilaa_") || rest.startsWith("hakunaa_") || rest.startsWith("wa_") ||
                    rest.startsWith("export_")) {
                    rest = rest.removePrefix("femilaa_").removePrefix("hakunaa_").removePrefix("wa_")
                        .removePrefix("export_")
                }
                rest = rest.substringBeforeLast(".")
                // Drop the trailing timestamp / numeric suffix, keep the readable part.
                rest.replace(Regex("_?\\d{4,}.*$"), "").trim('_')
                    .replace("_", " ")
            }
        }
        return if (readable.isNotBlank() && !readable.equals(tool, ignoreCase = true)) {
            "$tool • $readable"
        } else {
            tool
        } + if (ext.isNotBlank()) ".$ext" else ""
    }

    /** All cached tool outputs, newest first.
     *  v0.1.260 (audit H20): recursive — the pdf/ subdir outputs
     *  were invisible before, and wa_* WhatsApp files are listed too. */
    fun listCacheFiles(context: Context): List<CacheFile> {
        val dir = context.cacheDir ?: return emptyList()
        val files = try {
            // v0.1.360: cache/shared/ holds Share/View entries
            // (hard links/copies of results already listed from
            // their original place) — listing them too would
            // duplicate every shared result in the Cache tab.
            allCacheFiles(dir).filter {
                isCacheFile(it) && !SharedFiles.isShared(context, it)
            }
        } catch (_: Throwable) {
            return emptyList()
        }
        return files.sortedByDescending { it.lastModified() }.map {
            CacheFile(it, displayNameFor(it), toolNameFor(it.name), it.length(), it.lastModified())
        }
    }

    /** Milliseconds until this file expires (<= 0 means expired). */
    fun timeLeftMs(context: Context, file: File): Long {
        val age = System.currentTimeMillis() - file.lastModified()
        return getDurationMs(context) - age
    }

    fun formatTimeLeft(ms: Long): String {
        if (ms <= 0) return "Expired"
        val mins = ms / 60000L
        return when {
            mins < 1 -> "Expires in <1 min"
            mins < 60 -> "Expires in $mins min"
            mins % 60L == 0L -> "Expires in ${mins / 60} hr"
            else -> "Expires in ${mins / 60} hr ${mins % 60} min"
        }
    }

    /** v0.1.270 (C5): in-use registry — files owned by a running
     *  job (a long encode's input, a WhatsApp pick, a picked PDF)
     *  must not be deleted by cleanExpired while the job runs.
     *  cleanExpired only deletes files OLDER than the duration,
     *  and a long job's input is never modified while it runs, so
     *  it ages past the duration mid-job. Register the file when
     *  an activity adopts it as its current input, unregister
     *  when the activity drops it (replace / destroy). Canonical
     *  paths are compared, so a different File object for the
     *  same file still matches. The set lives in memory only —
     *  if the process dies, the entries die with it and the
     *  files clean normally on the next app start. */
    private val inUseFiles = Collections.synchronizedSet(mutableSetOf<String>())

    fun markInUse(file: File) {
        try { inUseFiles.add(file.canonicalPath) } catch (_: Throwable) { }
    }

    fun unmarkInUse(file: File) {
        try { inUseFiles.remove(file.canonicalPath) } catch (_: Throwable) { }
    }

    fun isInUse(file: File): Boolean {
        return try { inUseFiles.contains(file.canonicalPath) } catch (_: Throwable) { false }
    }

    /** Delete every cached file older than the chosen time. Returns count deleted.
     *  v0.1.260 (audit H20): recursive and name-agnostic — the cache
     *  dir is the app's private temp area, so EVERY expired file in
     *  it is cleaned (wa_pick_ / wa_img_resize_ intermediates,
     *  two-pass logs, thumbnails, edit/scan/book temps, download
     *  temps, and the pdf/ subdir outputs), not just femilaa_* in
     *  the root. Empty directories left behind are removed too. */
    /** v0.1.356 (H3): scanner/book draft pages live in the
     *  cache but belong to an unsaved draft whose page list
     *  is in filesDir (scanner_draft.txt / book_draft.txt,
     *  "page|raw" lines). cleanExpired deleted them after
     *  the cache duration, so a restored draft silently
     *  lost pages. Draft-referenced files are never
     *  expired; clearing the draft (save/discard) releases
     *  them to normal expiry. */
    private fun draftProtectedPaths(context: Context): Set<String> {
        val out = mutableSetOf<String>()
        for (name in listOf("scanner_draft.txt", "book_draft.txt")) {
            try {
                val draft = File(context.filesDir, name)
                if (!draft.exists()) continue
                for (line in draft.readLines()) {
                    if (line.startsWith("#")) continue
                    val sep = line.lastIndexOf('|')
                    if (sep < 0) continue
                    val page = line.substring(0, sep).trim()
                    val raw = line.substring(sep + 1).trim()
                    if (page.isNotEmpty()) {
                        try { out.add(File(page).canonicalPath) } catch (_: Throwable) { }
                    }
                    if (raw.isNotEmpty()) {
                        try { out.add(File(raw).canonicalPath) } catch (_: Throwable) { }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    fun cleanExpired(context: Context): Int {
        val durationMs = getDurationMs(context)
        // v0.1.358 (L4): never mass-delete on a bad duration.
        if (durationMs <= 0L) return 0
        val now = System.currentTimeMillis()
        var deleted = 0
        val dir = context.cacheDir ?: return 0
        val draftProtected = draftProtectedPaths(context)
        for (f in allCacheFiles(dir)) {
            try {
                // v0.1.270 (C5): never delete a file a running job
                // still owns — its input ages past the duration
                // mid-job because nothing modifies it while the
                // job runs. Everything else cleans exactly as
                // before.
                if (isInUse(f)) continue
                // v0.1.360: a shared entry must outlive the
                // user's cache duration — the receiving app may
                // still be reading/uploading it. Shared entries
                // are kept 24 hours from the share (the share
                // folder's time; a hard link shares the original
                // file's older timestamp), then expire normally.
                if (SharedFiles.isShared(context, f)) {
                    val sharedAt = f.parentFile?.lastModified() ?: f.lastModified()
                    if (now - sharedAt <= SharedFiles.RETENTION_MS) continue
                    if (f.delete()) deleted++
                    continue
                }
                if (draftProtected.isNotEmpty()) {
                    val canon = try { f.canonicalPath } catch (_: Throwable) { null }
                    if (canon != null && canon in draftProtected) continue
                }
                if (now - f.lastModified() > durationMs) {
                    if (f.delete()) deleted++
                }
            } catch (_: Throwable) {
            }
        }
        cleanEmptyDirs(dir)
        return deleted
    }

    /** Remove directories left empty by the clean (trim / split /
     *  images / jpg dirs). The cache root and the pdf/ dir are kept. */
    private fun cleanEmptyDirs(dir: File) {
        val children = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
        for (child in children) {
            try {
                if (child.isDirectory) {
                    cleanEmptyDirs(child)
                    if (child.name != "pdf" && (child.listFiles()?.isEmpty() == true)) {
                        child.delete()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** The cache file's own readable name: strip the femilaa_ /
     *  wa_ prefixes (twice — M-W1 double-prefixed files are
     *  femilaa_femilaa_*) and any trailing timestamp / numeric
     *  suffix (4+ digits, same rule as displayNameFor), so
     *  "femilaa_compressed_1701500000000.pdf" → "compressed" and
     *  "femilaa_smart_720p_1701500000000.mp4" → "smart_720p".
     *  Short meaningful numbers survive ("720p", "split 1-5").
     *  Returns "" when nothing readable is left. */
    private fun cleanCacheBaseName(name: String): String {
        var base = name.substringBeforeLast(".", name)
        // 2026-12-06 (L-3): strip export_ too — displayNameFor
        // already strips it (W-H2), so a Scanner export restored
        // as "export_original" here while displaying as "original"
        // there. Same loop shape as displayNameFor (repeated
        // prefixes strip repeatedly, e.g. femilaa_femilaa_); only
        // a LEADING prefix is ever removed, so a name like
        // "my_export_file" is untouched.
        while (base.startsWith("femilaa_") || base.startsWith("wa_") ||
            base.startsWith("export_")) {
            base = base.removePrefix("femilaa_").removePrefix("wa_")
                .removePrefix("export_")
        }
        base = base.replace(Regex("_?\\d{4,}.*$"), "").trim('_')
        return base.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
    }

    /** Kind + display name for restoring a cache file to Files.
     *  v0.1.260 (audit M-W9): the restore used to discard the
     *  original name entirely — every restore became
     *  Femilaa_<timestamp>.<ext>, unidentifiable in Files. The
     *  cleaned original name is now reused (see
     *  [cleanCacheBaseName]); the generic Femilaa_<timestamp>
     *  name is only the fallback when nothing readable is left
     *  (e.g. a bare timestamp file).
     *  2026-12-06 (W-M1): the IMAGE set gains bmp/gif/heic/
     *  tif/tiff and the AUDIO set gains aac/opus/oga — before,
     *  those restored into Movies/Femilaa as VIDEO with a video
     *  fallback MIME. Known video extensions are now an explicit
     *  set; anything else unknown goes to DOCUMENT (the generic
     *  Files collection) instead of wrongly claiming VIDEO. */
    fun restoreTarget(file: File): Pair<MediaStoreSaver.Kind, String> {
        val ext = file.name.substringAfterLast(".", "").lowercase()
        val stamp = java.text.SimpleDateFormat(
            "yyyyMMdd_HHmmss", java.util.Locale.US
        ).format(java.util.Date())
        val base = cleanCacheBaseName(file.name).ifBlank { null }
        return when (ext) {
            "mp3", "m4a", "wav", "ogg", "flac", "aac", "opus", "oga" ->
                MediaStoreSaver.Kind.AUDIO to "${base ?: "Femilaa_audio_$stamp"}.$ext"
            "jpg", "jpeg", "png", "webp", "avif", "bmp", "gif", "heic", "tif", "tiff" ->
                MediaStoreSaver.Kind.IMAGE to "${base ?: "Femilaa_image_$stamp"}.$ext"
            "pdf" ->
                MediaStoreSaver.Kind.DOCUMENT to "${base ?: "Femilaa_$stamp"}.$ext"
            "mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v", "ts", "mts", "flv", "wmv",
            "mpg", "m2ts" ->
                MediaStoreSaver.Kind.VIDEO to "${base ?: "Femilaa_video_$stamp"}.$ext"
            else ->
                MediaStoreSaver.Kind.DOCUMENT to
                    "${base ?: "Femilaa_$stamp"}${if (ext.isBlank()) "" else ".$ext"}"
        }
    }

    /** MIME type for opening a file with an external viewer.
     *  2026-12-06 (W-M1): gif/heic/tif/tiff and aac/opus/oga
     *  were missing entirely (returned the "* / *" wildcard — no thumbnail, grey
     *  F icon, generic chooser). heic and opus get their exact
     *  MIME (MimeTypeMap may return null for them); the rest join
     *  their class wildcard, as before. */
    fun mimeFor(file: File): String {
        return when (file.name.substringAfterLast(".", "").lowercase()) {
            "heic" -> "image/heic"
            "opus" -> "audio/opus"
            "mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v", "ts", "mts", "flv", "wmv",
            "mpg", "m2ts" -> "video/*"
            "mp3", "m4a", "wav", "ogg", "flac", "aac", "oga" -> "audio/*"
            "jpg", "jpeg", "png", "webp", "avif", "bmp", "gif", "tif", "tiff" -> "image/*"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            else -> "*/*"
        }
    }
}
