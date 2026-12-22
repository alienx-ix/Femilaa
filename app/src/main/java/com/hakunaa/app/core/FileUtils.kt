package com.hakunaa.app.core

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

object FileUtils {
    /** Copy [uri] into the app cache as [name].
     *  2026-12-06 (audit I-H7): returns NULL when the source
     *  cannot be opened (null stream) or 0 bytes are copied —
     *  the old code returned the File anyway, so a stale
     *  previous image at the same fixed name ("input_image")
     *  was silently loaded as if it were the picked one. The
     *  destination is deleted first, so no stale file survives
     *  a failed copy. Every caller must null-check. */
    fun copyUriToCache(
        context: Context, uri: Uri, name: String,
        onStorageFull: (() -> Unit)? = null
    ): File? {
        val out = File(context.cacheDir, name)
        try { out.delete() } catch (_: Throwable) { }
        // v0.1.364 (M12): early honest fail — when the provider
        // reports a size that cannot fit in the free cache space,
        // do not start a copy that is certain to die part-way
        // (cloud picks could copy for minutes, then surface as a
        // misleading "could not read"). Unknown size (cloud
        // providers often omit SIZE) still copies; an ENOSPC
        // during that copy is reported via onStorageFull below.
        try {
            val knownSize = fileSize(context.contentResolver, uri)
            if (knownSize > 0 && knownSize > context.cacheDir.usableSpace) {
                try { onStorageFull?.invoke() } catch (_: Throwable) { }
                return null
            }
        } catch (_: Throwable) {
        }
        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            stream.use { input ->
                out.outputStream().use { input.copyTo(it, 256 * 1024) }
            }
            if (out.exists() && out.length() > 0) out
            else {
                try { out.delete() } catch (_: Throwable) { }
                null
            }
        } catch (t: Throwable) {
            try { out.delete() } catch (_: Throwable) { }
            // v0.1.364 (M12): a disk-full copy failure is a
            // storage problem, not an unreadable file — tell the
            // caller so its message can say so honestly.
            val msg = (t.message ?: "") + " " + (t.cause?.message ?: "")
            if (msg.contains("No space", ignoreCase = true) ||
                msg.contains("ENOSPC", ignoreCase = true)
            ) {
                try { onStorageFull?.invoke() } catch (_: Throwable) { }
            }
            null
        }
    }

    fun fileName(resolver: ContentResolver, uri: Uri): String {
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index) ?: "file"
            }
        }
        return uri.lastPathSegment ?: "file"
    }

    fun fileSize(resolver: ContentResolver, uri: Uri): Long {
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                // v0.1.364 (M8): cloud providers may return the
                // SIZE column with a NULL value — getLong() on a
                // null reads 0, and a 0-byte "input size" made
                // every result look bigger ("Already optimized",
                // unsaveable). Null / negative = unknown (-1);
                // callers use the actual copied file's length.
                if (index >= 0 && !cursor.isNull(index)) {
                    val value = cursor.getLong(index)
                    if (value >= 0) return value
                }
            }
        }
        return -1L
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "unknown size"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }

    fun savedPercent(before: Long, after: Long): String {
        if (before <= 0 || after < 0) return ""
        val saved = (1.0 - after.toDouble() / before.toDouble()) * 100.0
        return "%.0f%% smaller".format(saved)
    }

    /** Decode a bitmap with its EXIF orientation applied
     *  (v0.1.66). BitmapFactory.decodeFile ignores EXIF, so a
     *  photo the camera saved as landscape pixels with a 90°
     *  EXIF tag displays as a small wide band instead of the
     *  full portrait image the user saw in the preview. This
     *  rotates (and mirrors, 2026-12-06 audit I-H11) the
     *  bitmap to its true upright orientation.
     *  Returns null when the file cannot be decoded. */
    /** EXIF orientation of [path] as a rotation in degrees (0/90/180/270). */
    fun exifRotationDegrees(path: String): Float {
        return try {
            val exif = androidx.exifinterface.media.ExifInterface(path)
            when (exif.getAttributeInt(
                androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
            )) {
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (_: Exception) {
            0f
        }
    }

    /** Full EXIF orientation value (1–8) of a file, or 1 (normal)
     *  when absent / unreadable. Unlike [exifRotationDegrees] this
     *  also reports the mirror orientations (2, 4, 5, 7). */
    fun exifOrientation(path: String): Int {
        return try {
            val exif = androidx.exifinterface.media.ExifInterface(path)
            val v = exif.getAttributeInt(
                androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
            )
            if (v in 1..8) v else 1
        } catch (_: Exception) {
            1
        }
    }

    /** Full EXIF orientation matrix (mirror + rotate) for [path],
     *  or null when the orientation is 1 (normal) / unreadable.
     *  2026-12-06 (audit I-H11): the old decode paths only
     *  rotated (90/180/270) and ignored the mirrored
     *  orientations 2, 4, 5, 7 — front-camera selfies on some
     *  phones displayed flipped. The matrices follow the EXIF
     *  spec (and mapRectForExif below): 2 = flip horizontal,
     *  4 = flip vertical, 5 = transpose (swap axes), 7 =
     *  transverse (anti-diagonal). Bitmap.createBitmap
     *  normalises the negative offsets, so the mirrored
     *  results land in positive coordinates. */
    fun exifOrientationMatrix(path: String): android.graphics.Matrix? {
        return when (exifOrientation(path)) {
            2 -> android.graphics.Matrix().apply { postScale(-1f, 1f) }
            3 -> android.graphics.Matrix().apply { postRotate(180f) }
            4 -> android.graphics.Matrix().apply { postScale(1f, -1f) }
            5 -> android.graphics.Matrix().apply { postRotate(90f); postScale(1f, -1f) }
            6 -> android.graphics.Matrix().apply { postRotate(90f) }
            7 -> android.graphics.Matrix().apply { postRotate(90f); postScale(-1f, 1f) }
            8 -> android.graphics.Matrix().apply { postRotate(-90f) }
            else -> null
        }
    }

    /** Apply the full EXIF orientation (mirror + rotate, 1–8)
     *  to [bitmap]. Returns the same bitmap when no transform
     *  is needed; recycles the input when a new bitmap is
     *  created. Returns null only if the transform fails. */
    fun applyExifOrientation(bitmap: android.graphics.Bitmap, path: String): android.graphics.Bitmap? {
        val matrix = exifOrientationMatrix(path) ?: return bitmap
        return try {
            val out = android.graphics.Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )
            bitmap.recycle()
            out
        } catch (_: Throwable) {
            null
        }
    }

    /** True when the EXIF orientation swaps width/height (5–8:
     *  the 90°/270° rotations and the two transposes). */
    fun exifSwapsDimensions(path: String): Boolean =
        exifOrientation(path) in 5..8

    /** Stored (raw) pixel dims corrected for the EXIF
     *  orientation — the dimensions the user actually sees.
     *  A portrait photo stored as landscape pixels + EXIF 90°
     *  reports (3024, 4032), not (4032, 3024). */
    fun exifCorrectedDims(path: String, rawW: Int, rawH: Int): Pair<Int, Int> =
        if (exifSwapsDimensions(path)) rawH to rawW else rawW to rawH

    /** Map a rect from a file's STORED (raw) pixel coordinates to the
     *  EXIF-corrected (displayed) coordinates, for the given EXIF
     *  orientation (1–8). The transform is a multiple of 90° plus an
     *  optional mirror, so the rect stays axis-aligned — the bounding
     *  box of the four mapped corners is exact. Returns the rect
     *  unchanged for orientation 1 (normal) or invalid sizes. */
    fun mapRectForExif(
        rect: android.graphics.Rect, orientation: Int, rawW: Int, rawH: Int
    ): android.graphics.Rect {
        if (orientation == 1 || rawW <= 0 || rawH <= 0) return rect
        return try {
            fun map(x: Int, y: Int): Pair<Int, Int> = when (orientation) {
                2 -> Pair(rawW - x, y)
                3 -> Pair(rawW - x, rawH - y)
                4 -> Pair(x, rawH - y)
                5 -> Pair(y, x)
                6 -> Pair(rawH - y, x)
                7 -> Pair(rawH - y, rawW - x)
                8 -> Pair(y, rawW - x)
                else -> Pair(x, y)
            }
            val corners = listOf(
                map(rect.left, rect.top),
                map(rect.right, rect.top),
                map(rect.left, rect.bottom),
                map(rect.right, rect.bottom)
            )
            val xs = corners.map { it.first }
            val ys = corners.map { it.second }
            android.graphics.Rect(xs.min(), ys.min(), xs.max(), ys.max())
        } catch (_: Exception) {
            rect
        }
    }

    /** Decode a bitmap with EXIF rotation applied. When [maxDim] > 0,
     *  downsample so the longest side is at most [maxDim] px — use a
     *  cap for DISPLAY (previews/thumbnails): a 50 MP photo decoded
     *  at full res is ~200 MB and crashes the app (OOM, audit H10).
     *  The screen can't show more pixels than it has, so a capped
     *  decode looks identical on screen and is much smoother (less
     *  memory, faster to draw). For OUTPUT (saving), pass 0 (the
     *  default) to keep full resolution. */
    fun decodeBitmapWithExif(path: String, maxDim: Int = 0): android.graphics.Bitmap? {
        val bmp = if (maxDim > 0) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > maxDim) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            android.graphics.BitmapFactory.decodeFile(path, opts) ?: return null
        } else {
            android.graphics.BitmapFactory.decodeFile(path) ?: return null
        }
        // 2026-12-06 (audit I-H11): the full orientation —
        // mirror (2, 4, 5, 7) as well as rotation — not just
        // the 90/180/270 rotation the old code applied here.
        return applyExifOrientation(bmp, path)
    }
}
