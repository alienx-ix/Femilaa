package com.hakunaa.app.image

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Govt Form Resize engine (new tool, user idea 2026-12-15):
 * government / exam forms demand an EXACT size — width x height
 * in px, cm or mm, a file-size range in KB, and JPG or PNG.
 * This engine produces exactly that, or says honestly when the
 * KB range cannot be met at the exact dimensions.
 *
 * Separate from ImageCompressor on purpose: the existing
 * compress algorithm / parameters are NOT touched. Everything
 * here is new, self-contained logic for this tool only.
 *
 * Photo: centre crop to the exact aspect (slight top bias so
 * faces stay in frame), then scale to the exact pixels — never
 * stretched.
 * Signature: tight ink crop (nothing cut), contrast clean,
 * placed on a white canvas fitted inside the exact pixels —
 * never stretched, ink never touches the edge.
 *
 * KB range: JPG quality is binary-searched so the file lands
 * inside [minKb, maxKb]. When even quality 100 is below the
 * minimum (common for small signatures), a standard JPEG
 * comment segment pads the file up into range — the image
 * itself stays untouched and the file is a valid JPEG every
 * portal accepts. PNG pads with a standard tEXt chunk the
 * same way. When even the lowest quality is above the maximum
 * at the exact dimensions, the smallest honest result is
 * returned with [Result.inRange] = false — dimensions are
 * never silently changed to hit a KB number.
 */
object GovtFormEngine {

    enum class Mode { PHOTO, SIGNATURE }
    enum class Unit { PX, CM, MM }
    enum class OutFormat(val extension: String, val mime: String) {
        JPG("jpg", "image/jpeg"),
        PNG("png", "image/png")
    }

    data class Requirement(
        val mode: Mode,
        val widthPx: Int,
        val heightPx: Int,
        val minKb: Int?,          // null = no minimum given
        val maxKb: Int?,          // null = no maximum given
        val format: OutFormat,
        /** User crop-adjust rect, normalized 0..1; null = auto. */
        val cropLeft: Float = 0f, val cropTop: Float = 0f,
        val cropRight: Float = 1f, val cropBottom: Float = 1f,
        val hasCrop: Boolean = false,
        /** Signature only: false = Original natural (default),
         *  true = Clean White background. */
        val cleanWhite: Boolean = false,
        /** v0.1.358 (M13): DPI written into the file metadata
         *  (JPEG JFIF density / PNG pHYs) so portals that read
         *  DPI see the chosen value. Metadata only — the
         *  encode/KB search is untouched. */
        val dpi: Int = DEFAULT_DPI
    )

    data class Result(
        val bytes: ByteArray,
        val widthPx: Int,
        val heightPx: Int,
        val format: OutFormat,
        /** True when the file size is inside the KB range given. */
        val inRange: Boolean,
        /** Honest note when the range could not be met, else null. */
        val note: String?
    ) {
        val sizeKb: Double get() = bytes.size / 1024.0
    }

    const val DEFAULT_DPI = 200
    const val MIN_PX = 10
    const val MAX_PX = 4000

    /** Exact pixels for a width/height value in [unit] at [dpi]. */
    fun toPx(value: Double, unit: Unit, dpi: Int): Int {
        val px = when (unit) {
            Unit.PX -> value
            Unit.CM -> value * dpi / 2.54
            Unit.MM -> value * dpi / 25.4
        }
        return px.roundToInt()
    }

    fun isValidPx(px: Int): Boolean = px in MIN_PX..MAX_PX

    /**
     * Build the exact-size output from [source] (already
     * EXIF-corrected by the caller). Runs on a worker thread.
     */
    fun process(source: Bitmap, req: Requirement): Result {
        val region = if (req.hasCrop) cropRegion(source, req) else source
        val fitted = when (req.mode) {
            Mode.PHOTO -> fitPhoto(region, req.widthPx, req.heightPx)
            Mode.SIGNATURE -> fitSignature(region, req.widthPx, req.heightPx, req.cleanWhite)
        }
        return try {
            encode(fitted, req)
        } finally {
            // v0.1.356 (H5): recycle only AFTER encode, and
            // never a bitmap still in use. fitPhoto can
            // return the crop region itself (createBitmap /
            // createScaledBitmap return the same object when
            // nothing changes); the old code recycled region
            // BEFORE encode, so an exact-size photo encoded
            // a recycled bitmap and failed / came out blank.
            if (fitted !== source && fitted !== region) {
                fitted.recycle()
            }
            if (region !== source) region.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Fit: exact pixels, never stretched
    // ------------------------------------------------------------------

    private fun cropRegion(source: Bitmap, req: Requirement): Bitmap {
        val left = (req.cropLeft.coerceIn(0f, 1f) * source.width).toInt()
            .coerceIn(0, source.width - 1)
        val top = (req.cropTop.coerceIn(0f, 1f) * source.height).toInt()
            .coerceIn(0, source.height - 1)
        val right = (req.cropRight.coerceIn(0f, 1f) * source.width).toInt()
            .coerceIn(left + 1, source.width)
        val bottom = (req.cropBottom.coerceIn(0f, 1f) * source.height).toInt()
            .coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }

    /** Centre crop to the target aspect (top-biased for faces),
     *  then scale to the exact pixels. */
    private fun fitPhoto(source: Bitmap, w: Int, h: Int): Bitmap {
        val targetAspect = w.toFloat() / h
        val srcAspect = source.width.toFloat() / source.height
        val cropW: Int
        val cropH: Int
        if (srcAspect > targetAspect) {
            cropH = source.height
            cropW = (source.height * targetAspect).roundToInt()
                .coerceIn(1, source.width)
        } else {
            cropW = source.width
            cropH = (source.width / targetAspect).roundToInt()
                .coerceIn(1, source.height)
        }
        val left = (source.width - cropW) / 2
        // 35% from the top instead of dead centre: heads sit in
        // the upper half of a portrait, so this keeps the face.
        val top = ((source.height - cropH) * 0.35f).roundToInt()
            .coerceIn(0, source.height - cropH)
        val cropped = Bitmap.createBitmap(source, left, top, cropW, cropH)
        val out = Bitmap.createScaledBitmap(cropped, w, h, true)
        if (cropped !== source && cropped !== out) cropped.recycle()
        return out
    }

    /**
     * Signature: find the ink, crop tight around it with a small
     * pad (nothing cut), clean the paper to white with a levels
     * stretch, then fit INSIDE the exact canvas on white with a
     * margin — aspect kept, ink clear of every edge.
     */
    private fun fitSignature(source: Bitmap, w: Int, h: Int, cleanWhite: Boolean): Bitmap {
        val bounds = inkBounds(source)
        val padX = max(2, bounds.width() / 25)
        val padY = max(2, bounds.height() / 25)
        val left = max(0, bounds.left - padX)
        val top = max(0, bounds.top - padY)
        val right = min(source.width, bounds.right + padX)
        val bottom = min(source.height, bounds.bottom + padY)
        val cropped = Bitmap.createBitmap(
            source, left, top, right - left, bottom - top
        )
        val cleaned = if (cleanWhite) cleanSignature(cropped) else cropped
        if (cropped !== source && cropped !== cleaned) cropped.recycle()

        val canvasBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        // Clean White = white canvas; Original = natural paper
        // colour sampled from the crop corners, untouched look.
        canvas.drawColor(
            if (cleanWhite) Color.WHITE else cornerColor(cleaned)
        )
        // Fit inside with a 4% margin on every side.
        val marginX = max(1, (w * 0.04f).roundToInt())
        val marginY = max(1, (h * 0.04f).roundToInt())
        val availW = max(1, w - marginX * 2)
        val availH = max(1, h - marginY * 2)
        val scale = min(
            availW.toFloat() / cleaned.width,
            availH.toFloat() / cleaned.height
        )
        val drawW = max(1, (cleaned.width * scale).roundToInt())
        val drawH = max(1, (cleaned.height * scale).roundToInt())
        val dst = Rect(
            (w - drawW) / 2, (h - drawH) / 2,
            (w - drawW) / 2 + drawW, (h - drawH) / 2 + drawH
        )
        canvas.drawBitmap(
            cleaned, null, dst,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )
        if (cleaned !== source && cleaned !== cropped) cleaned.recycle()
        if (cropped !== source && !cropped.isRecycled) cropped.recycle()
        return canvasBmp
    }

    /** v0.1.356 (H2): [pixel] composited over white paper.
     *  Opaque pixels pass through unchanged. */
    private fun compositeOverWhite(pixel: Int): Int {
        val a = Color.alpha(pixel)
        if (a == 0xFF) return pixel
        fun over(v: Int): Int = (v * a + 0xFF * (0xFF - a)) / 0xFF
        return Color.rgb(
            over(Color.red(pixel)),
            over(Color.green(pixel)),
            over(Color.blue(pixel))
        )
    }

    /** v0.1.356 (H2): [bitmap] flattened on white, or the
     *  original when fully opaque (alpha scan first — the
     *  signature canvas and opaque PNGs carry hasAlpha).
     *  Caller recycles the copy. */
    private fun flattenOnWhite(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val transparent = try {
            val row = IntArray(bitmap.width)
            var found = false
            var y = 0
            while (!found && y < bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                for (p in row) {
                    if (Color.alpha(p) != 0xFF) { found = true; break }
                }
                y++
            }
            found
        } catch (_: Throwable) {
            true
        }
        if (!transparent) return bitmap
        val out = Bitmap.createBitmap(
            bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return out
    }

    private fun cornerColor(bmp: Bitmap): Int {
        val pts = listOf(0 to 0, bmp.width - 1 to 0,
            0 to bmp.height - 1, bmp.width - 1 to bmp.height - 1)
        var r = 0; var g = 0; var b = 0
        for ((x, y) in pts) {
            // v0.1.356 (H2): transparent corners read as
            // black; composite over white (paper) first.
            val c = compositeOverWhite(bmp.getPixel(x, y))
            r += Color.red(c); g += Color.green(c); b += Color.blue(c)
        }
        return Color.rgb(r / 4, g / 4, b / 4)
    }

    /** Bounding box of "ink" pixels: clearly darker than paper,
     *  or strongly coloured (blue ink). Falls back to the whole
     *  image when nothing reads as ink (blank / very faint). */
    private fun inkBounds(source: Bitmap): Rect {
        // Scan a downscaled copy for speed on big photos.
        val step = max(1, max(source.width, source.height) / 800)
        var minX = source.width
        var minY = source.height
        var maxX = -1
        var maxY = -1
        var y = 0
        while (y < source.height) {
            var x = 0
            while (x < source.width) {
                // v0.1.356 (H2): transparent pixels are paper,
                // not ink — composite over white before the
                // ink test (they read as black, so a
                // transparent signature counted as all ink).
                val p = compositeOverWhite(source.getPixel(x, y))
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val lum = (r * 299 + g * 587 + b * 114) / 1000
                val spread = max(r, max(g, b)) - min(r, min(g, b))
                if (lum < 190 || spread > 70) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += step
            }
            y += step
        }
        if (maxX < 0) return Rect(0, 0, source.width, source.height)
        // The scan stepped, so widen by one step each side.
        return Rect(
            max(0, minX - step), max(0, minY - step),
            min(source.width, maxX + step + 1),
            min(source.height, maxY + step + 1)
        )
    }

    /** Levels stretch: paper grey -> white, ink -> deep. Per
     *  channel so blue ink stays blue, just cleaner. */
    private fun cleanSignature(src: Bitmap): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val pixels = IntArray(out.width * out.height)
        out.getPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        val lo = 45f
        val hi = 225f
        fun stretch(v: Int): Int =
            (((v - lo) * 255f) / (hi - lo)).roundToInt().coerceIn(0, 255)
        for (i in pixels.indices) {
            // v0.1.356 (H2): transparent paper must clean to
            // white, not stretch its black RGB to black.
            val p = compositeOverWhite(pixels[i])
            pixels[i] = Color.rgb(
                stretch(Color.red(p)),
                stretch(Color.green(p)),
                stretch(Color.blue(p))
            )
        }
        out.setPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        return out
    }

    // ------------------------------------------------------------------
    // Encode: exact dimensions, KB range by quality search
    // ------------------------------------------------------------------

    private fun encode(bitmap: Bitmap, req: Requirement): Result {
        val minBytes = req.minKb?.let { it * 1024 }
        val maxBytes = req.maxKb?.let { it * 1024 }
        return when (req.format) {
            OutFormat.JPG -> {
                // v0.1.356 (H2): JPG has no alpha — flatten
                // transparent areas (photo) on white once,
                // before the quality search reuses it. PNG
                // keeps transparency; the signature canvas
                // is already opaque paper.
                val flat = flattenOnWhite(bitmap)
                try {
                    encodeJpg(flat, req, minBytes, maxBytes)
                } finally {
                    if (flat !== bitmap) flat.recycle()
                }
            }
            OutFormat.PNG -> encodePng(bitmap, req, minBytes, maxBytes)
        }
    }

    private fun encodeJpg(
        bitmap: Bitmap, req: Requirement, minBytes: Int?, maxBytes: Int?
    ): Result {
        fun jpgAt(quality: Int): ByteArray {
            val bos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            return bos.toByteArray()
        }
        // No size limit given: best quality, done.
        if (minBytes == null && maxBytes == null) {
            return Result(withDpiMetadata(jpgAt(95), req, null), req.widthPx, req.heightPx,
                OutFormat.JPG, true, null)
        }
        val hi = jpgAt(100)
        if (maxBytes != null && hi.size > maxBytes) {
            // Binary search the highest quality that fits max.
            var lo = 5
            var hiQ = 100
            var best: ByteArray? = null
            while (lo <= hiQ) {
                val mid = (lo + hiQ) / 2
                val bytes = jpgAt(mid)
                if (bytes.size <= maxBytes) {
                    best = bytes
                    lo = mid + 1
                } else {
                    hiQ = mid - 1
                }
            }
            if (best == null) {
                // Even quality 5 is over: smallest honest result.
                val smallest = withDpiMetadata(jpgAt(5), req, null)
                return Result(smallest, req.widthPx, req.heightPx,
                    OutFormat.JPG, false,
                    "Smallest possible at ${req.widthPx} × ${req.heightPx} px " +
                        "is ${kb(smallest.size)} KB — above your max. " +
                        "Reduce width / height or raise max KB.")
            }
            return finish(best, req, minBytes, maxBytes)
        }
        // Quality 100 already fits max (or no max): use it, then
        // pad up to the minimum if needed.
        return finish(hi, req, minBytes, maxBytes)
    }

    private fun encodePng(
        bitmap: Bitmap, req: Requirement, minBytes: Int?, maxBytes: Int?
    ): Result {
        fun pngOf(bmp: Bitmap): ByteArray {
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
            return bos.toByteArray()
        }
        var bytes = pngOf(bitmap)
        if (maxBytes != null && bytes.size > maxBytes) {
            // PNG is lossless; fewer colour levels = smaller file
            // at the SAME dimensions. Try gentler first.
            for (levels in intArrayOf(64, 32, 16, 8)) {
                val reduced = posterize(bitmap, levels)
                val candidate = pngOf(reduced)
                if (reduced !== bitmap) reduced.recycle()
                bytes = candidate
                if (bytes.size <= maxBytes) break
            }
            if (bytes.size > maxBytes) {
                return Result(bytes, req.widthPx, req.heightPx,
                    OutFormat.PNG, false,
                    "Smallest PNG at ${req.widthPx} × ${req.heightPx} px " +
                        "is ${kb(bytes.size)} KB — above your max. " +
                        "JPG usually fits govt form limits better.")
            }
        }
        return finish(bytes, req, minBytes, maxBytes)
    }

    /** Pad up to the minimum KB when under it; report honestly. */
    private fun finish(
        bytes: ByteArray, req: Requirement, minBytes: Int?, maxBytes: Int?
    ): Result {
        // v0.1.358 (M13): stamp DPI metadata first (tiny
        // header chunk), then the existing pad logic runs
        // exactly as before. Skipped only if it would push
        // an in-range file past maxBytes.
        var out = withDpiMetadata(bytes, req, maxBytes)
        if (minBytes != null && out.size < minBytes) {
            // Aim a little inside the range, never past max.
            val target = if (maxBytes != null) {
                min(maxBytes, minBytes + 512)
            } else {
                minBytes + 512
            }
            out = when (req.format) {
                OutFormat.JPG -> padJpeg(out, target)
                OutFormat.PNG -> padPng(out, target)
            }
        }
        val inRange = (minBytes == null || out.size >= minBytes) &&
            (maxBytes == null || out.size <= maxBytes)
        return Result(
            out, req.widthPx, req.heightPx, req.format, inRange,
            if (inRange) null else
                "Closest possible is ${kb(out.size)} KB at the exact size."
        )
    }

    /** Insert JPEG COM (comment) segments after the SOI marker
     *  until the file reaches [targetBytes]. Valid JPEG; the
     *  picture data is untouched. */
    private fun padJpeg(jpeg: ByteArray, targetBytes: Int): ByteArray {
        if (jpeg.size >= targetBytes) return jpeg
        if (jpeg.size < 2 ||
            jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()
        ) return jpeg
        val out = ByteArrayOutputStream()
        out.write(jpeg, 0, 2) // SOI
        var remaining = targetBytes - jpeg.size
        while (remaining > 0) {
            // One COM segment: FF FE + 2-byte length (incl. itself).
            val segTotal = min(remaining, 65537)
            if (segTotal < 4) {
                // Too small for a segment header: grow the target
                // by the few bytes needed (still inside range —
                // caller aimed 512 B inside).
                val fill = 4
                out.write(0xFF); out.write(0xFE)
                out.write(0); out.write(2)
                remaining -= fill
                break
            }
            val len = segTotal - 2 // length field value
            out.write(0xFF); out.write(0xFE)
            out.write(len shr 8); out.write(len and 0xFF)
            repeat(len - 2) { out.write(0x20) } // spaces
            remaining -= segTotal
        }
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    /** Insert a PNG tEXt chunk before IEND until the file
     *  reaches [targetBytes]. Valid PNG; pixels untouched. */
    private fun padPng(png: ByteArray, targetBytes: Int): ByteArray {
        if (png.size >= targetBytes) return png
        // IEND is the last 12 bytes of a well-formed PNG.
        if (png.size < 12) return png
        val iendStart = png.size - 12
        val keyword = "Comment".toByteArray(Charsets.US_ASCII)
        // Chunk overhead: 4 length + 4 type + keyword + 1 NUL + 4 CRC.
        val overhead = 4 + 4 + keyword.size + 1 + 4
        val need = targetBytes - png.size
        if (need < overhead) return png // caller aims 512 B inside
        val textLen = need - overhead
        val type = "tEXt".toByteArray(Charsets.US_ASCII)
        val data = ByteArray(keyword.size + 1 + textLen)
        System.arraycopy(keyword, 0, data, 0, keyword.size)
        data[keyword.size] = 0
        for (i in keyword.size + 1 until data.size) data[i] = 0x20
        val crc = CRC32()
        crc.update(type)
        crc.update(data)
        val out = ByteArrayOutputStream()
        out.write(png, 0, iendStart)
        writeInt32(out, data.size)
        out.write(type)
        out.write(data)
        writeInt32(out, crc.value.toInt())
        out.write(png, iendStart, 12)
        return out.toByteArray()
    }

    private fun writeInt32(out: ByteArrayOutputStream, v: Int) {
        out.write(v shr 24); out.write(v shr 16)
        out.write(v shr 8); out.write(v)
    }

    /** Reduce each channel to [levels] steps (PNG size control). */
    private fun posterize(src: Bitmap, levels: Int): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val pixels = IntArray(out.width * out.height)
        out.getPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        val step = 255f / (levels - 1)
        fun q(v: Int): Int = ((v / step).roundToInt() * step)
            .roundToInt().coerceIn(0, 255)
        for (i in pixels.indices) {
            val p = pixels[i]
            // v0.1.356 (H2): keep alpha — Color.rgb forced
            // opaque, turning transparent areas black.
            pixels[i] = Color.argb(
                Color.alpha(p),
                q(Color.red(p)), q(Color.green(p)), q(Color.blue(p))
            )
        }
        out.setPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        return out
    }

    /** JPEG: set JFIF APP0 density (units=1, dpi). PNG: insert
     *  pHYs (pixels/metre) after IHDR. Returns input unchanged
     *  on any doubt or if it would exceed [maxBytes]. */
    private fun withDpiMetadata(
        bytes: ByteArray, req: Requirement, maxBytes: Int?
    ): ByteArray {
        val dpi = req.dpi.coerceIn(50, 1200)
        return try {
            when (req.format) {
                OutFormat.JPG -> {
                    // SOI + APP0 "JFIF\0" layout from Android
                    // Bitmap.compress: FF D8 FF E0 len(2)
                    // 4A 46 49 46 00 ver(2) units(1) Xd(2) Yd(2)
                    if (bytes.size < 18) return bytes
                    if (bytes[0] != 0xFF.toByte() ||
                        bytes[1] != 0xD8.toByte() ||
                        bytes[2] != 0xFF.toByte() ||
                        bytes[3] != 0xE0.toByte()
                    ) return bytes
                    if (bytes[6] != 'J'.code.toByte() ||
                        bytes[7] != 'F'.code.toByte() ||
                        bytes[8] != 'I'.code.toByte() ||
                        bytes[9] != 'F'.code.toByte()
                    ) return bytes
                    val out = bytes.copyOf()
                    out[13] = 1 // units: dots per inch
                    out[14] = (dpi shr 8).toByte()
                    out[15] = dpi.toByte()
                    out[16] = (dpi shr 8).toByte()
                    out[17] = dpi.toByte()
                    out // same size — KB range unaffected
                }
                OutFormat.PNG -> {
                    // Signature(8) + IHDR chunk(25) = 33.
                    if (bytes.size < 33) return bytes
                    if (maxBytes != null &&
                        bytes.size + 21 > maxBytes
                    ) return bytes
                    val ppm = (dpi / 0.0254).roundToInt()
                    val data = ByteArray(9)
                    data[0] = (ppm shr 24).toByte()
                    data[1] = (ppm shr 16).toByte()
                    data[2] = (ppm shr 8).toByte()
                    data[3] = ppm.toByte()
                    data[4] = (ppm shr 24).toByte()
                    data[5] = (ppm shr 16).toByte()
                    data[6] = (ppm shr 8).toByte()
                    data[7] = ppm.toByte()
                    data[8] = 1 // unit: metre
                    val type = "pHYs".toByteArray(Charsets.US_ASCII)
                    val crc = CRC32()
                    crc.update(type)
                    crc.update(data)
                    val out = ByteArrayOutputStream()
                    out.write(bytes, 0, 33)
                    writeInt32(out, data.size)
                    out.write(type)
                    out.write(data)
                    writeInt32(out, crc.value.toInt())
                    out.write(bytes, 33, bytes.size - 33)
                    out.toByteArray()
                }
            }
        } catch (_: Throwable) {
            bytes
        }
    }

    private fun kb(bytes: Int): String =
        String.format("%.1f", bytes / 1024.0)
}
