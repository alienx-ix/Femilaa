package com.hakunaa.app.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.hakunaa.app.core.FileUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.CRC32

/**
 * Image compression — Android Bitmap, on-device.
 * Photos: JPEG quality 85% is visually lossless and much smaller
 * than the camera original. WebP is ~25–35% smaller than JPEG.
 * AVIF is ~50% smaller than JPEG but slow on older phones, so it
 * is an option for later, not the default. AVIF encode goes through
 * FFmpegKit (libaom-av1, verified present in ffmpeg-kit-full-gpl
 * 8.1.9); TIFF/BMP use pure-Kotlin writers, no new library.
 */
object ImageCompressor {
    /** Every format has its real MIME type — MediaStore MUST get
     *  the right one (v0.1.123 fix): TIFF/AVIF files were saved
     *  as "image/jpeg", so Gallery could not open them at all.
     *  GIF is new (FFmpeg). HEIC is INPUT ONLY — this FFmpeg
     *  build has no HEIF muxer, so HEIC output is not offered
     *  (and the user's phone has no HEVC decoder to check it). */
    enum class Format(val extension: String, val mime: String) {
        JPEG("jpg", "image/jpeg"),
        WEBP("webp", "image/webp"),
        PNG("png", "image/png"),
        TIFF("tif", "image/tiff"),
        BMP("bmp", "image/bmp"),
        AVIF("avif", "image/avif"),
        GIF("gif", "image/gif"),
        HEIC("heic", "image/heic")
    }

    /**
     * Sampled decode + EXIF orientation (v0.1.350 memory): the
     * same power-of-two sample [compress] always used, but if
     * the decode/orient runs out of memory (48/108 MP on a
     * low-RAM phone) the sample doubles and retries instead of
     * failing outright. Quality parameters never change; only
     * under real memory pressure do dimensions step down.
     * Returns null when the file cannot be decoded at all.
     */
    private fun decodeSampledWithExif(input: File, maxDimension: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(input.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        var sample = 1
        val largest = maxOf(options.outWidth, options.outHeight)
        while (largest / sample > maxDimension) sample *= 2
        while (true) {
            var raw: Bitmap? = null
            try {
                raw = BitmapFactory.decodeFile(
                    input.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                ) ?: return null
                // v0.1.260 (audit H6): EXIF orientation applied so
                // a portrait photo saves upright, not sideways.
                val oriented = applyExifRotation(raw, input.absolutePath)
                if (oriented != null) return oriented
                // Orientation failed (usually OOM creating the
                // rotated bitmap): free the raw copy and retry
                // at half resolution if there is room to step down.
                try { raw.recycle() } catch (_: Throwable) { }
                if (largest / sample <= 512) return null
                sample *= 2
            } catch (_: OutOfMemoryError) {
                try { raw?.recycle() } catch (_: Throwable) { }
                if (largest / sample <= 512) return null
                sample *= 2
            }
        }
    }

    /** v0.1.364 (M5): outcome of a large-image operation, the
     *  same honest pattern v0.1.363 Adjust uses — FULL at the
     *  original dimensions, REDUCED when a bounded decode had
     *  to shrink an extremely large photo (the UI must say
     *  so, never a silent shrink), FAILED, or
     *  FAILED_TOO_LARGE when even the reduced path cannot. */
    enum class LargeOutcome { FULL, REDUCED, FAILED, FAILED_TOO_LARGE }

    /** v0.1.364 (M5): pixel cap for paths that must hold a
     *  whole bitmap (Convert JPEG/PNG/WebP, Rotate, DP Crop).
     *  At/under it the old full decode runs unchanged; above
     *  it a sampled decode bounds RAM (48 MP ≈ 192 MB bitmap,
     *  and decodeSampledWithExif steps down further on OOM)
     *  instead of the old full decode of a 200 MP photo
     *  (~800 MB, which failed or OOMed). Quality parameters
     *  never change — only dimensions, reported as REDUCED. */
    private const val MAX_BITMAP_PIXELS = 48L * 1000 * 1000

    /** EXIF-corrected pixel count of [input], or -1. */
    private fun pixelCountOf(input: File): Long {
        val dims = correctedDimsOf(input) ?: return -1L
        return dims.first.toLong() * dims.second.toLong()
    }

    /** v0.1.364 (M5): bounded EXIF-aware decode. Full decode
     *  at/under [MAX_BITMAP_PIXELS] (exact old behaviour);
     *  sampled decode above it. Returns bitmap + true when
     *  the bitmap is smaller than the photo (reduced), so
     *  callers report it honestly. Null = cannot decode. */
    fun decodeBoundedWithExif(input: File): Pair<Bitmap, Boolean>? {
        val dims = correctedDimsOf(input) ?: return null
        val pixels = dims.first.toLong() * dims.second.toLong()
        if (pixels <= MAX_BITMAP_PIXELS) {
            val bmp = try {
                FileUtils.decodeBitmapWithExif(input.absolutePath)
            } catch (_: OutOfMemoryError) {
                null
            }
            if (bmp != null) return bmp to false
            // Full decode OOMed even under the cap (low-RAM
            // phone): fall through to the sampled decode,
            // which steps down until it fits.
        }
        // Longest-side cap that keeps pixels near the cap for
        // this aspect ratio; sampling is power-of-two, so the
        // result may land below the cap — still REDUCED.
        val longest = maxOf(dims.first, dims.second)
        val shortest = minOf(dims.first, dims.second).coerceAtLeast(1)
        val maxDim = kotlin.math.sqrt(
            MAX_BITMAP_PIXELS.toDouble() * longest / shortest
        ).toInt().coerceAtLeast(1)
        val bmp = decodeSampledWithExif(input, maxDim) ?: return null
        val reduced = bmp.width < dims.first || bmp.height < dims.second
        return bmp to reduced
    }

    /** Power-of-two sample bringing [w]x[h] near the bitmap
     *  cap (1 when already at/under it). */
    private fun sampleForPixels(w: Int, h: Int): Int {
        var sample = 1
        while ((w / sample).toLong() * (h / sample).toLong() >
            MAX_BITMAP_PIXELS
        ) sample *= 2
        return sample
    }

    /** Encode an already-decoded [bitmap] as [format] at
     * [quality] — the exact encoders [compress] always used.
     * Does NOT recycle [bitmap] (caller owns it), so level
     * ladders can encode every quality from ONE decode. */
    /** v0.1.356 (H2): flatten alpha on white for formats with
     *  no alpha (JPEG/BMP/TIFF/AVIF — transparent areas
     *  encoded straight came out BLACK). Returns the
     *  original when fully opaque: hasAlpha() is also true
     *  for opaque PNGs, so scan alpha first (one reusable
     *  row, early exit) instead of always copying a
     *  full-size bitmap. Caller recycles the copy. */
    private fun flattenOnWhite(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val transparent = try {
            val row = IntArray(bitmap.width)
            var found = false
            var y = 0
            while (!found && y < bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                for (p in row) {
                    if ((p ushr 24) != 0xFF) { found = true; break }
                }
                y++
            }
            found
        } catch (_: Throwable) {
            true // cannot verify: flatten to be safe
        }
        if (!transparent) return bitmap
        val out = Bitmap.createBitmap(
            bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return out
    }

    /** v0.1.356 (H2): JPEG-encode [bitmap] flattened on
     *  white (see [flattenOnWhite]); quality unchanged.
     *  Does not recycle [bitmap] (caller owns it). */
    /** v0.1.356: a missing/0-byte output (storage filled
     *  mid-write; Bitmap.compress can also return false) is a
     *  failure, never a success. Deletes the empty file so it
     *  cannot be mistaken for a result. */
    private fun validOutput(output: File): Boolean {
        val ok = output.exists() && output.length() > 0L
        if (!ok) {
            try { output.delete() } catch (_: Throwable) { }
        }
        return ok
    }

    private fun compressJpegOnWhite(
        bitmap: Bitmap, quality: Int, out: OutputStream
    ): Boolean {
        val flat = flattenOnWhite(bitmap)
        try {
            return flat.compress(Bitmap.CompressFormat.JPEG, quality, out)
        } finally {
            if (flat !== bitmap) {
                try { flat.recycle() } catch (_: Throwable) { }
            }
        }
    }

    private fun encodeBitmap(
        bitmap: Bitmap,
        output: File,
        quality: Int,
        format: Format
    ): Boolean {
        return try {
            when (format) {
                Format.TIFF -> writeTiff(bitmap, output)
                Format.BMP -> writeBmp(bitmap, output)
                else -> {
                    // WEBP_LOSSY needs API 30+; WEBP works on all
                    // supported APIs here.
                    val compressFormat = when (format) {
                        Format.JPEG -> Bitmap.CompressFormat.JPEG
                        Format.WEBP -> Bitmap.CompressFormat.WEBP
                        Format.PNG -> Bitmap.CompressFormat.PNG
                        else -> Bitmap.CompressFormat.JPEG
                    }
                    val toEncode = if (format == Format.JPEG) {
                        flattenOnWhite(bitmap)
                    } else {
                        bitmap
                    }
                    var wrote = false
                    try {
                        FileOutputStream(output).use { out ->
                            wrote = toEncode.compress(compressFormat, quality, out)
                        }
                    } finally {
                        if (toEncode !== bitmap) {
                            try { toEncode.recycle() } catch (_: Throwable) { }
                        }
                    }
                    wrote && validOutput(output)
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun compress(
        input: File,
        output: File,
        quality: Int = 85,
        format: Format = Format.JPEG,
        maxDimension: Int = 2048
    ): Boolean {
        return try {
            val bitmap = decodeSampledWithExif(input, maxDimension)
                ?: return false
            // TIFF/BMP have no Bitmap.CompressFormat — pure-Kotlin
            // writers below. AVIF goes through FFmpegKit (libaom-av1).
            if (format == Format.AVIF) {
                bitmap.recycle()
                val avif = convertToAvif(input, output, quality)
                return avif == LargeOutcome.FULL ||
                    avif == LargeOutcome.REDUCED
            }
            val ok = encodeBitmap(bitmap, output, quality, format)
            bitmap.recycle()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Region decode (v0.1.350 memory): decode ONLY the
     * EXIF-corrected [dispRect] of [input] (BitmapRegionDecoder)
     * and orient it, so a crop of a 108 MP photo never holds
     * the full image. Returns null on any mismatch/failure —
     * callers fall back to the old full decode, so the result
     * is never worse than before.
     */
    private fun decodeRegionWithExif(
        input: File,
        dispRect: android.graphics.Rect,
        sample: Int = 1
    ): Bitmap? {
        var decoder: android.graphics.BitmapRegionDecoder? = null
        var raw: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            val rawW = bounds.outWidth
            val rawH = bounds.outHeight
            if (rawW <= 0 || rawH <= 0) return null
            val orientation = FileUtils.exifOrientation(input.absolutePath)
            val (dispW, dispH) = FileUtils.exifCorrectedDims(
                input.absolutePath, rawW, rawH
            )
            if (dispRect.left < 0 || dispRect.top < 0 ||
                dispRect.right > dispW || dispRect.bottom > dispH ||
                dispRect.width() <= 0 || dispRect.height() <= 0
            ) return null
            // Inverse orientation maps display -> stored coords
            // (6<->8 swap; 2,3,4,5,7 are their own inverse).
            val inverse = when (orientation) {
                6 -> 8
                8 -> 6
                else -> orientation
            }
            val rawRect = FileUtils.mapRectForExif(
                android.graphics.Rect(dispRect), inverse, dispW, dispH
            )
            if (rawRect.left < 0 || rawRect.top < 0 ||
                rawRect.right > rawW || rawRect.bottom > rawH ||
                rawRect.width() <= 0 || rawRect.height() <= 0
            ) return null
            decoder = android.graphics.BitmapRegionDecoder.newInstance(
                input.absolutePath, false
            ) ?: return null
            raw = decoder.decodeRegion(
                rawRect,
                BitmapFactory.Options().apply {
                    inSampleSize = sample.coerceAtLeast(1)
                }
            ) ?: return null
            val oriented = applyExifRotation(raw, input.absolutePath)
            if (oriented == null) {
                try { raw.recycle() } catch (_: Throwable) { }
                return null
            }
            raw = null // ownership moved (recycled if rotated)
            // v0.1.364 (M5): a sampled region decode (huge
            // rect) lands near rect/sample — accept ±1 px of
            // decoder rounding; an unsampled decode must
            // still match the rect exactly.
            val expectW = maxOf(1, dispRect.width() / sample.coerceAtLeast(1))
            val expectH = maxOf(1, dispRect.height() / sample.coerceAtLeast(1))
            if (kotlin.math.abs(oriented.width - expectW) > 1 ||
                kotlin.math.abs(oriented.height - expectH) > 1
            ) {
                try { oriented.recycle() } catch (_: Throwable) { }
                return null
            }
            oriented
        } catch (_: Throwable) {
            try { raw?.recycle() } catch (_: Throwable) { }
            null
        } finally {
            try { decoder?.recycle() } catch (_: Throwable) { }
        }
    }

    /**
     * Resize image: scale the image so its longest side is at most
     * [maxDimension] pixels, keeping the aspect ratio. Returns true
     * on success. The output format is JPEG 90%.
     */
    fun resize(input: File, output: File, maxDimension: Int): Boolean {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, options)
            val largest = maxOf(options.outWidth, options.outHeight)
            if (largest <= maxDimension) {
                // Already small enough — copy it as-is.
                input.copyTo(output, overwrite = true)
                return output.length() == input.length() &&
                    validOutput(output)
            }
            // 2026-12-06 (audit H-8): the target dims MUST come
            // from the EXIF-CORRECTED bitmap, not the raw stored
            // bounds above. For orientations 5–8 the corrected
            // bitmap has swapped dims, so targets computed from
            // outWidth/outHeight stretched a portrait photo to
            // transposed dims (e.g. 4032×3024 stored → scaled to
            // 1600×1200 instead of 1200×1600). The scale factor
            // is identical either way (the longest side is the
            // same swapped or not); only which side gets which
            // target changes. JPEG 90 and the format are untouched.
            // v0.1.350 (memory): decode sampled (still at/above
            // the target size, so the exact scale below keeps
            // the same quality) instead of full-decoding a
            // 108 MP photo to shrink it. Target dims come from
            // the EXIF-corrected bounds — same values the full
            // bitmap gave (audit H-8 above).
            val (dispW, dispH) = FileUtils.exifCorrectedDims(
                input.absolutePath, options.outWidth, options.outHeight
            )
            val scale = maxDimension.toFloat() / largest.toFloat()
            val targetW = (dispW * scale).toInt().coerceAtLeast(1)
            val targetH = (dispH * scale).toInt().coerceAtLeast(1)
            var sample = 1
            while (largest / (sample * 2) >= maxDimension) sample *= 2
            val bitmap = decodeSampledWithExif(
                input, largest / sample
            ) ?: return false
            val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            val flat = flattenOnWhite(scaled)
            FileOutputStream(output).use { out ->
                flat.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            if (flat !== scaled) flat.recycle()
            bitmap.recycle()
            scaled.recycle()
            validOutput(output)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Convert image format: re-encode the image as [format]
     * (JPEG / PNG / WEBP / GIF / TIFF / BMP / AVIF) at [quality].
     * TIFF and BMP use pure-Kotlin writers (no new library);
     * AVIF encodes via FFmpegKit (libaom-av1), GIF via FFmpegKit
     * (palettegen, best 256 colours). A HEIC input (iPhone photo)
     * is decoded to a temp PNG with FFmpeg first — Android's
     * BitmapFactory cannot read HEIC on phones without an HEVC
     * decoder. Returns true on success.
     *
     * v0.1.364 (M5): extremely large photos (200 MP) no longer
     * full-decode into RAM. BMP/TIFF stream region-decoded
     * strips at FULL size; JPEG/PNG/WebP use a bounded sampled
     * decode; AVIF/GIF retry scaled near 90 MP (the v0.1.363
     * Adjust cap) when the full-size encode fails. Quality
     * parameters are unchanged in every path; a reduced result
     * is reported via [convertFormatOutcome], never silent.
     */
    fun convertFormat(input: File, output: File, format: Format, quality: Int = 90): Boolean {
        val outcome = convertFormatOutcome(input, output, format, quality)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [convertFormat] with the honest large-photo outcome. */
    fun convertFormatOutcome(
        input: File, output: File, format: Format, quality: Int = 90
    ): LargeOutcome {
        // HEIC input: decode to a temp PNG first, convert from there.
        var tempHeic: File? = null
        var src = input
        return try {
            if (formatOf(input) == Format.HEIC) {
                tempHeic = File(input.parent, "femilaa_heic_${System.currentTimeMillis()}.png")
                if (!decodeHeicToPng(input, tempHeic)) {
                    return LargeOutcome.FAILED
                }
                src = tempHeic
            }
            val pixels = pixelCountOf(src)
            when (format) {
                Format.TIFF, Format.BMP -> {
                    // Streamed strips keep FULL size at any
                    // megapixel count; region decode is
                    // unsupported for some inputs (BMP/TIFF/
                    // GIF/AVIF), which fall back to the bounded
                    // bitmap decode below.
                    // Only huge photos stream — normal sizes
                    // keep the exact old bitmap path below.
                    val streamed = if (pixels <= MAX_BITMAP_PIXELS) {
                        false
                    } else if (format == Format.TIFF) {
                        writeTiffStreamed(src, output)
                    } else {
                        writeBmpStreamed(src, output)
                    }
                    if (streamed) return LargeOutcome.FULL
                    val (bitmap, reduced) = decodeBoundedWithExif(src)
                        ?: return largeFail(pixels)
                    val ok = if (format == Format.TIFF) {
                        writeTiff(bitmap, output)
                    } else {
                        writeBmp(bitmap, output)
                    }
                    bitmap.recycle()
                    if (!ok) largeFail(pixels)
                    else if (reduced) LargeOutcome.REDUCED
                    else LargeOutcome.FULL
                }
                Format.AVIF, Format.GIF -> {
                    val first = if (format == Format.AVIF) {
                        convertToAvif(src, output, quality)
                    } else {
                        convertToGif(src, output)
                    }
                    if (first != LargeOutcome.FAILED) return first
                    // Full-size FFmpeg frame/encode failed.
                    // Only an extremely large photo gets the
                    // reduced retry (near 90 MP, as Adjust);
                    // anything else is a plain failure, exactly
                    // as before.
                    val dims = correctedDimsOf(src)
                    if (dims == null || pixels <= 90L * 1000 * 1000) {
                        return LargeOutcome.FAILED
                    }
                    val scale = kotlin.math.sqrt(
                        (90.0 * 1000 * 1000) / pixels.toDouble()
                    )
                    val outW = maxOf(2, (dims.first * scale).toInt() / 2 * 2)
                    val outH = maxOf(2, (dims.second * scale).toInt() / 2 * 2)
                    val retry = if (format == Format.AVIF) {
                        convertToAvif(src, output, quality, outW, outH)
                    } else {
                        convertToGif(src, output, outW, outH)
                    }
                    if (retry == LargeOutcome.FAILED) {
                        LargeOutcome.FAILED_TOO_LARGE
                    } else {
                        LargeOutcome.REDUCED
                    }
                }
                else -> {
                    val (bitmap, reduced) = decodeBoundedWithExif(src)
                        ?: return largeFail(pixels)
                    val compressFormat = when (format) {
                        Format.JPEG -> Bitmap.CompressFormat.JPEG
                        Format.WEBP -> Bitmap.CompressFormat.WEBP
                        Format.PNG -> Bitmap.CompressFormat.PNG
                        else -> Bitmap.CompressFormat.JPEG
                    }
                    var wrote = false
                    try {
                        FileOutputStream(output).use { out ->
                            // v0.1.356 (H2): JPEG has no alpha —
                            // flatten transparent areas on white
                            // (they came out black). PNG/WebP keep
                            // their transparency untouched.
                            wrote = if (format == Format.JPEG) {
                                compressJpegOnWhite(bitmap, quality, out)
                            } else {
                                bitmap.compress(compressFormat, quality, out)
                            }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                    if (!wrote || !validOutput(output)) largeFail(pixels)
                    else if (reduced) LargeOutcome.REDUCED
                    else LargeOutcome.FULL
                }
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        } finally {
            try { tempHeic?.delete() } catch (_: Throwable) { }
        }
    }

    /** Failure kind by size: an extremely large photo that
     *  even the bounded path could not handle is told apart
     *  from an ordinary failure. */
    private fun largeFail(pixels: Long): LargeOutcome =
        if (pixels > MAX_BITMAP_PIXELS) LargeOutcome.FAILED_TOO_LARGE
        else LargeOutcome.FAILED

    /**
     * GIF encode via FFmpegKit (native gif encoder + palettegen,
     * both in ffmpeg-kit-full-gpl). One still frame, best 256
     * colours. Blocking call. [outW]/[outH] > 0 scale first
     * (the v0.1.364 reduced fallback for huge photos).
     */
    private fun convertToGif(
        input: File, output: File, outW: Int = 0, outH: Int = 0
    ): LargeOutcome {
        return try {
            val scalePart = if (outW > 0 && outH > 0) {
                "scale=$outW:$outH,"
            } else ""
            val argv = arrayOf(
                "-y", "-i", input.absolutePath,
                "-vf", scalePart +
                    "split[s0][s1];[s0]palettegen=stats_mode=single[p];[s1][p]paletteuse",
                "-frames:v", "1", output.absolutePath
            )
            val session = FFmpegKit.executeWithArguments(argv)
            val ok = ReturnCode.isSuccess(session.returnCode) &&
                validOutput(output)
            if (!ok) {
                try { output.delete() } catch (_: Throwable) { }
                LargeOutcome.FAILED
            } else if (outW > 0 && outH > 0) {
                LargeOutcome.REDUCED
            } else {
                LargeOutcome.FULL
            }
        } catch (_: Throwable) {
            try { output.delete() } catch (_: Throwable) { }
            LargeOutcome.FAILED
        }
    }

    /**
     * Decode one HEIC/HEIF still image to PNG with FFmpeg (mov
     * demuxer + native HEVC decoder — both in ffmpeg-kit-full-gpl).
     * Blocking call.
     */
    fun decodeHeicToPng(input: File, output: File): Boolean {
        return try {
            val argv = arrayOf(
                "-y", "-i", input.absolutePath,
                "-frames:v", "1", output.absolutePath
            )
            val session = FFmpegKit.executeWithArguments(argv)
            val ok = ReturnCode.isSuccess(session.returnCode) &&
                output.exists() && output.length() > 0
            if (!ok) {
                try { output.delete() } catch (_: Throwable) { }
            }
            ok
        } catch (_: Throwable) {
            try { output.delete() } catch (_: Throwable) { }
            false
        }
    }

    /** Little-endian writers for the BMP/TIFF helpers below. */
    private fun writeShortLE(out: OutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }

    private fun writeIntLE(out: OutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }

    /**
     * Standard 24-bit uncompressed BMP writer (BITMAPFILEHEADER +
     * BITMAPINFOHEADER, bottom-up BGR rows padded to 4 bytes).
     * Produces a valid .bmp any normal viewer can open.
     */
    private fun writeBmp(bitmap: Bitmap, output: File): Boolean {
        // v0.1.356 (H2): 24-bit BMP has no alpha — flatten
        // transparent areas on white (they came out black).
        val src = try {
            flattenOnWhite(bitmap)
        } catch (_: Throwable) {
            return false
        }
        return try {
            val w = src.width
            val h = src.height
            val rowSize = ((w * 3 + 3) / 4) * 4
            val imageSize = rowSize * h
            // v0.1.350 (memory): one reusable row buffer instead
            // of a full w*h IntArray (108 MP = ~432 MB saved).
            // Same bytes written, row by row.
            val pixels = IntArray(w)
            FileOutputStream(output).use { out ->
                out.write(byteArrayOf(0x42, 0x4D)) // "BM"
                writeIntLE(out, 54 + imageSize)
                writeIntLE(out, 0)
                writeIntLE(out, 54)
                writeIntLE(out, 40) // BITMAPINFOHEADER size
                writeIntLE(out, w)
                writeIntLE(out, h) // positive = bottom-up
                writeShortLE(out, 1) // planes
                writeShortLE(out, 24) // bits per pixel
                writeIntLE(out, 0) // BI_RGB, uncompressed
                writeIntLE(out, imageSize)
                writeIntLE(out, 2835) // ~72 dpi horizontal
                writeIntLE(out, 2835) // ~72 dpi vertical
                writeIntLE(out, 0)
                writeIntLE(out, 0)
                val pad = rowSize - w * 3
                val padBytes = ByteArray(pad)
                val row = ByteArray(w * 3)
                for (y in h - 1 downTo 0) {
                    src.getPixels(pixels, 0, w, 0, y, w, 1)
                    for (x in 0 until w) {
                        val p = pixels[x]
                        row[x * 3] = (p and 0xFF).toByte() // B
                        row[x * 3 + 1] = ((p shr 8) and 0xFF).toByte() // G
                        row[x * 3 + 2] = ((p shr 16) and 0xFF).toByte() // R
                    }
                    out.write(row)
                    if (pad > 0) out.write(padBytes)
                }
            }
            validOutput(output)
        } catch (_: Throwable) {
            false
        } finally {
            if (src !== bitmap) {
                try { src.recycle() } catch (_: Throwable) { }
            }
        }
    }

    /**
     * Minimal uncompressed TIFF writer (little-endian, one strip,
     * 8 bits per sample, RGB). Layout: 8-byte header, IFD at 8
     * (2 + 10 entries x 12 + 4 = 126 bytes, ends at 134),
     * BitsPerSample array (6 bytes) at 134, pixel data at 140.
     * Produces a valid .tif any normal viewer can open.
     */
    private fun writeTiff(bitmap: Bitmap, output: File): Boolean {
        // v0.1.356 (H2): this TIFF is RGB-only (no alpha) —
        // flatten transparent areas on white (black before).
        val src = try {
            flattenOnWhite(bitmap)
        } catch (_: Throwable) {
            return false
        }
        return try {
            val w = src.width
            val h = src.height
            val pixelBytes = w * h * 3
            val bitsOffset = 134
            val dataOffset = 140
            // v0.1.350 (memory): reusable row buffer, same bytes.
            val pixels = IntArray(w)
            FileOutputStream(output).use { out ->
                out.write(byteArrayOf(0x49, 0x49)) // "II", little-endian
                writeShortLE(out, 42)
                writeIntLE(out, 8) // first IFD offset
                writeShortLE(out, 10) // entry count
                fun entry(tag: Int, type: Int, count: Int, value: Int) {
                    writeShortLE(out, tag)
                    writeShortLE(out, type)
                    writeIntLE(out, count)
                    writeIntLE(out, value)
                }
                entry(256, 4, 1, w) // ImageWidth, LONG
                entry(257, 4, 1, h) // ImageLength, LONG
                entry(258, 3, 3, bitsOffset) // BitsPerSample, SHORT x3
                entry(259, 3, 1, 1) // Compression = none
                entry(262, 3, 1, 2) // PhotometricInterpretation = RGB
                entry(273, 4, 1, dataOffset) // StripOffsets
                entry(277, 3, 1, 3) // SamplesPerPixel
                entry(278, 4, 1, h) // RowsPerStrip
                entry(279, 4, 1, pixelBytes) // StripByteCounts
                entry(284, 3, 1, 1) // PlanarConfiguration = chunky
                writeIntLE(out, 0) // no next IFD
                writeShortLE(out, 8)
                writeShortLE(out, 8)
                writeShortLE(out, 8)
                val row = ByteArray(w * 3)
                for (y in 0 until h) {
                    src.getPixels(pixels, 0, w, 0, y, w, 1)
                    for (x in 0 until w) {
                        val p = pixels[x]
                        row[x * 3] = ((p shr 16) and 0xFF).toByte() // R
                        row[x * 3 + 1] = ((p shr 8) and 0xFF).toByte() // G
                        row[x * 3 + 2] = (p and 0xFF).toByte() // B
                    }
                    out.write(row)
                }
            }
            validOutput(output)
        } catch (_: Throwable) {
            false
        } finally {
            if (src !== bitmap) {
                try { src.recycle() } catch (_: Throwable) { }
            }
        }
    }

    /** Blend one ARGB pixel over white (alpha formats with
     *  no alpha channel: transparent must come out white,
     *  not black). Opaque pixels pass through exact. */
    private fun blendOnWhite(p: Int): Int {
        val a = p ushr 24
        if (a == 0xFF) return p
        if (a == 0) return 0xFFFFFFFF.toInt()
        val inv = 255 - a
        val r = (((p shr 16) and 0xFF) * a + 255 * inv) / 255
        val g = (((p shr 8) and 0xFF) * a + 255 * inv) / 255
        val b = ((p and 0xFF) * a + 255 * inv) / 255
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** v0.1.364 (M5): BMP at FULL size for a huge photo —
     *  region-decode strips (bottom-up, as BMP rows run)
     *  and write them one by one; peak RAM is one strip,
     *  whatever the megapixels. Same header/bytes layout as
     *  [writeBmp], alpha blended on white. False when region
     *  decode is unsupported (caller falls back bounded). */
    private fun writeBmpStreamed(input: File, output: File): Boolean {
        val dims = correctedDimsOf(input) ?: return false
        val (w, h) = dims
        val rowSize = ((w * 3 + 3) / 4) * 4
        val imageSize = rowSize.toLong() * h.toLong()
        // BMP header fields are 32-bit; beyond that the
        // bounded fallback (reduced) is the honest path.
        if (imageSize > Int.MAX_VALUE - 54L) return false
        return try {
            val stripRows = maxOf(1, (1024 * 1024) / maxOf(1, w))
            val pixels = IntArray(w)
            var ok = true
            java.io.BufferedOutputStream(FileOutputStream(output), 256 * 1024).use { out ->
                out.write(byteArrayOf(0x42, 0x4D)) // "BM"
                writeIntLE(out, 54 + imageSize.toInt())
                writeIntLE(out, 0)
                writeIntLE(out, 54)
                writeIntLE(out, 40)
                writeIntLE(out, w)
                writeIntLE(out, h)
                writeShortLE(out, 1)
                writeShortLE(out, 24)
                writeIntLE(out, 0)
                writeIntLE(out, imageSize.toInt())
                writeIntLE(out, 2835)
                writeIntLE(out, 2835)
                writeIntLE(out, 0)
                writeIntLE(out, 0)
                val padBytes = ByteArray(rowSize - w * 3)
                val row = ByteArray(w * 3)
                var bottom = h
                while (bottom > 0 && ok) {
                    val top = maxOf(0, bottom - stripRows)
                    val strip = decodeRegionWithExif(
                        input, android.graphics.Rect(0, top, w, bottom)
                    )
                    if (strip == null) { ok = false; break }
                    for (y in bottom - 1 downTo top) {
                        strip.getPixels(pixels, 0, w, 0, y - top, w, 1)
                        for (x in 0 until w) {
                            val p = blendOnWhite(pixels[x])
                            row[x * 3] = (p and 0xFF).toByte()
                            row[x * 3 + 1] = ((p shr 8) and 0xFF).toByte()
                            row[x * 3 + 2] = ((p shr 16) and 0xFF).toByte()
                        }
                        out.write(row)
                        if (padBytes.isNotEmpty()) out.write(padBytes)
                    }
                    strip.recycle()
                    bottom = top
                }
            }
            if (!ok || output.length() != 54L + imageSize) {
                try { output.delete() } catch (_: Throwable) { }
                false
            } else {
                true
            }
        } catch (_: Throwable) {
            try { output.delete() } catch (_: Throwable) { }
            false
        }
    }

    /** v0.1.364 (M5): TIFF at FULL size for a huge photo —
     *  region-decode strips top-down, same layout as
     *  [writeTiff], alpha blended on white. */
    private fun writeTiffStreamed(input: File, output: File): Boolean {
        val dims = correctedDimsOf(input) ?: return false
        val (w, h) = dims
        val pixelBytes = w.toLong() * h.toLong() * 3L
        if (pixelBytes > Int.MAX_VALUE - 140L) return false
        return try {
            val stripRows = maxOf(1, (1024 * 1024) / maxOf(1, w))
            val pixels = IntArray(w)
            var ok = true
            java.io.BufferedOutputStream(FileOutputStream(output), 256 * 1024).use { out ->
                out.write(byteArrayOf(0x49, 0x49)) // "II"
                writeShortLE(out, 42)
                writeIntLE(out, 8)
                writeShortLE(out, 10)
                fun entry(tag: Int, type: Int, count: Int, value: Int) {
                    writeShortLE(out, tag)
                    writeShortLE(out, type)
                    writeIntLE(out, count)
                    writeIntLE(out, value)
                }
                entry(256, 4, 1, w)
                entry(257, 4, 1, h)
                entry(258, 3, 3, 134)
                entry(259, 3, 1, 1)
                entry(262, 3, 1, 2)
                entry(273, 4, 1, 140)
                entry(277, 3, 1, 3)
                entry(278, 4, 1, h)
                entry(279, 4, 1, pixelBytes.toInt())
                entry(284, 3, 1, 1)
                writeIntLE(out, 0)
                writeShortLE(out, 8)
                writeShortLE(out, 8)
                writeShortLE(out, 8)
                val row = ByteArray(w * 3)
                var top = 0
                while (top < h && ok) {
                    val bottom = minOf(h, top + stripRows)
                    val strip = decodeRegionWithExif(
                        input, android.graphics.Rect(0, top, w, bottom)
                    )
                    if (strip == null) { ok = false; break }
                    for (y in top until bottom) {
                        strip.getPixels(pixels, 0, w, 0, y - top, w, 1)
                        for (x in 0 until w) {
                            val p = blendOnWhite(pixels[x])
                            row[x * 3] = ((p shr 16) and 0xFF).toByte()
                            row[x * 3 + 1] = ((p shr 8) and 0xFF).toByte()
                            row[x * 3 + 2] = (p and 0xFF).toByte()
                        }
                        out.write(row)
                    }
                    strip.recycle()
                    top = bottom
                }
            }
            if (!ok || output.length() != 140L + pixelBytes) {
                try { output.delete() } catch (_: Throwable) { }
                false
            } else {
                true
            }
        } catch (_: Throwable) {
            try { output.delete() } catch (_: Throwable) { }
            false
        }
    }

    /**
     * AVIF encode via FFmpegKit (libaom-av1 + avif muxer, both
     * verified present in ffmpeg-kit-full-gpl 8.1.9). Blocking
     * call. Quality 0..100 maps to libaom CRF 63..0 (lower CRF =
     * better quality). JPEG/PNG inputs go straight to FFmpeg;
     * anything else is decoded to a temp PNG first (FFmpeg reads
     * the temp, which is deleted afterwards).
     */
    /** v0.1.356 (H2): true when the PNG carries alpha —
     *  IHDR colour type 4/6, or a tRNS chunk. Header/chunk
     *  walk only (no pixel decode), stops at IDAT. */
    private fun pngHasAlphaChannel(file: File): Boolean {
        return try {
            java.io.BufferedInputStream(
                java.io.FileInputStream(file)
            ).use { inp ->
                val sig = ByteArray(8)
                if (inp.read(sig) != 8) return false
                val header = ByteArray(8)
                while (true) {
                    if (inp.read(header) != 8) return false
                    val len = ((header[0].toInt() and 0xFF) shl 24) or
                        ((header[1].toInt() and 0xFF) shl 16) or
                        ((header[2].toInt() and 0xFF) shl 8) or
                        (header[3].toInt() and 0xFF)
                    val type = String(header, 4, 4, Charsets.US_ASCII)
                    if (type == "tRNS") return true
                    if (type == "IDAT" || type == "IEND" || len < 0) {
                        return false
                    }
                    if (type == "IHDR") {
                        val ihdr = ByteArray(len)
                        var read = 0
                        while (read < len) {
                            val n = inp.read(ihdr, read, len - read)
                            if (n < 0) return false
                            read += n
                        }
                        // Colour type is IHDR byte 9.
                        if (len > 9 &&
                            (ihdr[9].toInt() == 4 || ihdr[9].toInt() == 6)
                        ) return true
                    } else {
                        var skipped = 0L
                        val toSkip = len.toLong()
                        while (skipped < toSkip) {
                            val n = inp.skip(toSkip - skipped)
                            if (n <= 0) {
                                if (inp.read() < 0) return false
                                skipped++
                            } else {
                                skipped += n
                            }
                        }
                    }
                    // Chunk CRC.
                    var crcSkipped = 0L
                    while (crcSkipped < 4) {
                        val n = inp.skip(4 - crcSkipped)
                        if (n <= 0) {
                            if (inp.read() < 0) return false
                            crcSkipped++
                        } else {
                            crcSkipped += n
                        }
                    }
                }
                @Suppress("UNREACHABLE_CODE") false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun convertToAvif(
        input: File, output: File, quality: Int,
        outW: Int = 0, outH: Int = 0
    ): LargeOutcome {
        var temp: File? = null
        var reduced = outW > 0 && outH > 0
        return try {
            var srcFile = input
            val srcFormat = formatOf(input)
            if (srcFormat != Format.JPEG && srcFormat != Format.PNG) {
                // v0.1.364 (M5): bounded EXIF-aware decode
                // (was a full decode — a 200 MP WebP/BMP to
                // AVIF held ~800 MB). The I-H11 orientation
                // fix lives inside the helper; the temp PNG
                // is lossless, so quality is unchanged.
                val decoded = decodeBoundedWithExif(input)
                    ?: return LargeOutcome.FAILED
                val bitmap = decoded.first
                if (decoded.second) reduced = true
                temp = File(
                    input.parent,
                    "femilaa_avif_${System.currentTimeMillis()}.png"
                )
                // v0.1.356 (H2): AVIF here is yuv420p (no
                // alpha) — flatten transparent areas on
                // white in the temp, else they turn black.
                val flat = flattenOnWhite(bitmap)
                FileOutputStream(temp).use { out ->
                    flat.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (flat !== bitmap) flat.recycle()
                bitmap.recycle()
                srcFile = temp
            } else if (srcFormat == Format.PNG && pngHasAlphaChannel(input)) {
                // v0.1.356 (H2): same flatten for a transparent
                // PNG, which otherwise went straight to
                // FFmpeg and lost alpha to black. Opaque PNGs
                // keep the straight path (header check only,
                // no decode). Orientation handling unchanged.
                // v0.1.364 (M5): bounded decode, as above.
                val decoded = decodeBoundedWithExif(input)
                val bitmap = decoded?.first
                if (bitmap != null) {
                    val flat = flattenOnWhite(bitmap)
                    if (flat !== bitmap) {
                        if (decoded.second) reduced = true
                        temp = File(
                            input.parent,
                            "femilaa_avif_${System.currentTimeMillis()}.png"
                        )
                        FileOutputStream(temp).use { out ->
                            flat.compress(
                                Bitmap.CompressFormat.PNG, 100, out
                            )
                        }
                        flat.recycle()
                        srcFile = temp
                    }
                    bitmap.recycle()
                }
            }
            // -still-picture 1: single-frame AVIF still image.
            // -cpu-used 6: fast encode, still visually lossless
            // at these CRF values.
            val crf = ((100 - quality.coerceIn(0, 100)) * 63 / 100)
                .coerceIn(0, 63)
            // v0.1.364 (M5): the reduced retry scales in
            // FFmpeg before the encoder; CRF (quality) is
            // the exact same value either way.
            val argv = if (outW > 0 && outH > 0) {
                arrayOf(
                    "-y", "-i", srcFile.absolutePath,
                    "-vf", "scale=$outW:$outH",
                    "-c:v", "libaom-av1", "-pix_fmt", "yuv420p",
                    "-crf", crf.toString(), "-cpu-used", "6",
                    "-still-picture", "1", output.absolutePath
                )
            } else {
                arrayOf(
                    "-y", "-i", srcFile.absolutePath,
                    "-c:v", "libaom-av1", "-pix_fmt", "yuv420p",
                    "-crf", crf.toString(), "-cpu-used", "6",
                    "-still-picture", "1", output.absolutePath
                )
            }
            val session = FFmpegKit.executeWithArguments(argv)
            val ok = ReturnCode.isSuccess(session.returnCode) &&
                validOutput(output)
            if (!ok) {
                try { output.delete() } catch (_: Throwable) { }
                LargeOutcome.FAILED
            } else if (reduced) {
                LargeOutcome.REDUCED
            } else {
                LargeOutcome.FULL
            }
        } catch (_: Throwable) {
            try { output.delete() } catch (_: Throwable) { }
            LargeOutcome.FAILED
        } finally {
            try { temp?.delete() } catch (_: Throwable) { }
        }
    }

    /**
     * Best image compression: try EVERY setting level — JPEG 85%,
     * WebP 85% (25–35% smaller than JPEG), JPEG 70%, WebP 70%,
     * JPEG 60% — and keep the SMALLEST output, not just the first
     * one that is smaller. Best means best: the app tries them all
     * and hands back the smallest file. A compress never hands back
     * a bigger file. The user requires it: in ANY situation, the
     * output must never be bigger than the original.
     * Returns a Triple: (output file, format used, settings note).
     * The note is "" if JPEG 85% won, or names the stronger setting
     * used. Returns null if even the strongest settings could not
     * shrink it (in that case NO output file is left behind).
     * [outputBase] is the file path without extension; the real
     * extension (.jpg/.webp) depends on which format won.
     */
    /** Detect a file's image format from its magic bytes (most reliable). */
    fun formatOf(file: File): Format {
        return try {
            val bytes = ByteArray(16)
            java.io.FileInputStream(file).use { it.read(bytes) }
            when {
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> Format.JPEG
                bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                    bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> Format.PNG
                bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
                    bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
                    bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
                    bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte() -> Format.WEBP
                bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte() -> Format.BMP
                // v0.1.356: GIF magic was missing — a GIF fell
                // through to JPEG attempts and silently became
                // a static first-frame JPG with no warning.
                bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() &&
                    bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte() -> Format.GIF
                bytes[0] == 0x49.toByte() && bytes[1] == 0x49.toByte() &&
                    bytes[2] == 0x2A.toByte() && bytes[3] == 0x00.toByte() -> Format.TIFF
                bytes[0] == 0x4D.toByte() && bytes[1] == 0x4D.toByte() &&
                    bytes[2] == 0x00.toByte() && bytes[3] == 0x2A.toByte() -> Format.TIFF
                bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
                    bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
                    bytes[8] == 0x66.toByte() && bytes[9] == 0x74.toByte() &&
                    bytes[10] == 0x79.toByte() && bytes[11] == 0x70.toByte() &&
                    bytes[12] == 0x61.toByte() && bytes[13] == 0x76.toByte() &&
                    bytes[14] == 0x69.toByte() && bytes[15] == 0x66.toByte() -> Format.AVIF
                // HEIC/HEIF: an ftyp box whose brand is heic/heix/
                // hevc/hevx/mif1/msf1. (AVIF is caught above — its
                // brand is "avif", not in this set.)
                bytes[4] == 0x66.toByte() && bytes[5] == 0x74.toByte() &&
                    bytes[6] == 0x79.toByte() && bytes[7] == 0x70.toByte() &&
                    String(bytes, 8, 4, Charsets.US_ASCII) in
                        setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1") -> Format.HEIC
                else -> Format.JPEG
            }
        } catch (_: Throwable) {
            Format.JPEG
        }
    }

    /** v0.1.364 (Low): skip exactly [n] bytes of a stream
     *  without holding them in RAM. False at EOF. */
    private fun skipFully(inp: java.io.InputStream, n: Long): Boolean {
        var left = n
        while (left > 0) {
            val skipped = inp.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                if (inp.read() < 0) return false
                left--
            }
        }
        return true
    }

    /** Read exactly [buf] bytes; false at EOF. */
    private fun readExactOrEof(inp: java.io.InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val n = inp.read(buf, read, buf.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    /** v0.1.356: true for an animated GIF — bitmap tools
     *  only see the first frame, so callers warn instead of
     *  silently flattening it. v0.1.358 (M12): parse GIF
     *  blocks and count image descriptors (>1 = animated),
     *  which also catches animated GIFs with no NETSCAPE
     *  loop extension. v0.1.364 (Low): STREAMED — the old
     *  version readBytes() the whole file, so checking a
     *  huge GIF held it all in RAM; now blocks are skipped
     *  through an 8 KB buffer and the scan stops at the
     *  second frame. */
    fun isAnimatedGif(file: File): Boolean {
        if (formatOf(file) != Format.GIF) return false
        return try {
            java.io.BufferedInputStream(
                java.io.FileInputStream(file), 8192
            ).use { inp ->
                val header = ByteArray(13)
                if (!readExactOrEof(inp, header)) return false
                val packed = header[10].toInt() and 0xFF
                if (packed and 0x80 != 0) {
                    val gct = 3L * (1 shl ((packed and 0x07) + 1))
                    if (!skipFully(inp, gct)) return false
                }
                // GIF sub-blocks: size byte + that many bytes,
                // ended by a zero size byte.
                fun skipSubBlocks(): Boolean {
                    while (true) {
                        val len = inp.read()
                        if (len < 0) return false
                        if (len == 0) return true
                        if (!skipFully(inp, len.toLong())) return false
                    }
                }
                var frames = 0
                while (true) {
                    when (inp.read()) {
                        -1, 0x3B -> return frames > 1 // EOF / trailer
                        0x21 -> { // extension: label + sub-blocks
                            if (inp.read() < 0) return frames > 1
                            if (!skipSubBlocks()) return frames > 1
                        }
                        0x2C -> { // image descriptor
                            frames++
                            if (frames > 1) return true
                            val desc = ByteArray(9)
                            if (!readExactOrEof(inp, desc)) return false
                            val iPacked = desc[8].toInt() and 0xFF
                            if (iPacked and 0x80 != 0) {
                                val lct = 3L * (1 shl ((iPacked and 0x07) + 1))
                                if (!skipFully(inp, lct)) return false
                            }
                            if (inp.read() < 0) return false // LZW min code
                            if (!skipSubBlocks()) return false
                        }
                        else -> return frames > 1
                    }
                }
                @Suppress("UNREACHABLE_CODE") false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** v0.1.358 (M12): animated WebP (VP8X animation flag or
     *  ANIM chunk) — bitmap tools keep the first frame only,
     *  so callers warn. Detection only, no encode change.
     *  v0.1.364 (Low): STREAMED chunk walk (was readBytes()
     *  of the whole file); chunk payloads are skipped, and
     *  ANIM/VP8X sit at the front, so a huge still WebP is
     *  only walked chunk-header by chunk-header. */
    fun isAnimatedWebP(file: File): Boolean {
        if (formatOf(file) != Format.WEBP) return false
        return try {
            java.io.BufferedInputStream(
                java.io.FileInputStream(file), 8192
            ).use { inp ->
                // RIFF....WEBP header.
                if (!skipFully(inp, 12)) return false
                val chunkHeader = ByteArray(8)
                while (readExactOrEof(inp, chunkHeader)) {
                    val fourcc = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                    val size = (chunkHeader[4].toInt() and 0xFF) or
                        ((chunkHeader[5].toInt() and 0xFF) shl 8) or
                        ((chunkHeader[6].toInt() and 0xFF) shl 16) or
                        ((chunkHeader[7].toInt() and 0xFF) shl 24)
                    if (size < 0) return false
                    if (fourcc == "ANIM" || fourcc == "ANMF") return true
                    if (fourcc == "VP8X" && size >= 1) {
                        // VP8X flags byte: animation bit 0x02.
                        val flags = inp.read()
                        if (flags < 0) return false
                        if (flags and 0x02 != 0) return true
                        if (!skipFully(inp, (size - 1).toLong() + (size % 2))) {
                            return false
                        }
                    } else {
                        if (!skipFully(inp, size.toLong() + (size % 2))) {
                            return false
                        }
                    }
                }
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun isAnimatedImage(file: File): Boolean =
        isAnimatedGif(file) || isAnimatedWebP(file)

    fun compressBest(input: File, outputBase: File): Triple<File, Format, String>? {
        val inputSize = input.length()
        // Keep the ORIGINAL format — a JPG stays a JPG, a WebP stays a
        // WebP (no surprise format change). PNG photos shrink via JPEG.
        val attempts = when (formatOf(input)) {
            Format.JPEG -> listOf(
                Triple(85, Format.JPEG, ""),
                Triple(70, Format.JPEG, " (used JPEG 70%)"),
                Triple(60, Format.JPEG, " (used JPEG 60%)")
            )
            Format.WEBP -> listOf(
                Triple(85, Format.WEBP, ""),
                Triple(70, Format.WEBP, " (used WebP 70%)"),
                Triple(60, Format.WEBP, " (used WebP 60%)")
            )
            Format.PNG, Format.TIFF, Format.BMP, Format.AVIF,
            Format.GIF, Format.HEIC -> listOf(
                Triple(100, Format.PNG, ""),
                Triple(85, Format.JPEG, " (used JPEG 85%)"),
                Triple(70, Format.JPEG, " (used JPEG 70%)")
            )
        }
        var bestFile: File? = null
        var bestFormat = Format.JPEG
        var bestNote = ""
        var bestSize = Long.MAX_VALUE
        // v0.1.350 (memory): ONE sampled decode for every level
        // (was a fresh decode per attempt). Same bitmap, same
        // qualities/formats, same outputs.
        val bitmap = decodeSampledWithExif(input, 2048) ?: return null
        // Try every level and keep the smallest output.
        for ((quality, format, note) in attempts) {
            val candidate = File(
                outputBase.parent,
                "${outputBase.nameWithoutExtension}_try${quality}_${format.extension}.${format.extension}"
            )
            val ok = encodeBitmap(bitmap, candidate, quality, format)
            if (!ok || !candidate.exists()) {
                try { candidate.delete() } catch (_: Throwable) { }
                continue
            }
            val size = candidate.length()
            if (size in 1 until inputSize && size < bestSize) {
                // Smallest so far — keep it, drop the old best.
                try { bestFile?.delete() } catch (_: Throwable) { }
                bestFile = candidate
                bestFormat = format
                bestNote = note
                bestSize = size
            } else {
                try { candidate.delete() } catch (_: Throwable) { }
            }
        }
        bitmap.recycle()
        if (bestFile != null && isAnimatedImage(input)) {
            bestNote += " (animated image: first frame only)"
        }
        return if (bestFile != null) Triple(bestFile, bestFormat, bestNote) else null
    }

    /**
     * Resize to a target file size (Puma's "Resize to KB, MB"):
     * binary-search the JPEG quality until the output is at or
     * under [targetBytes]. If even quality 10 is still too big,
     * the smallest attempt is returned. Returns the output file,
     * or null on failure.
     */
    fun compressToTargetSize(input: File, output: File, targetBytes: Long): File? {
        return try {
            // Small-file downscale (v0.1.126): decode at most 2048 px
            // (same as Smart/Quality), so small targets are actually
            // reachable — a full-res 16 MP photo cannot reach 100 KB
            // even at quality 10. WhatsApp Optimize already resizes
            // to 1600 px first, so this is a no-op for it.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            var sample = 1
            val largest = maxOf(bounds.outWidth, bounds.outHeight)
            while (largest / sample > 2048) sample *= 2
            val raw = BitmapFactory.decodeFile(
                input.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            // v0.1.270 (C4): apply the EXIF rotation — the preview
            // is EXIF-aware, so a portrait photo saved from the
            // raw pixels came out sideways. Only the decode
            // changes; the binary search / qualities / format are
            // untouched. (applyExifRotation recycles the raw
            // bitmap when it creates a rotated one.)
            val bitmap = applyExifRotation(raw, input.absolutePath)
            if (bitmap == null) {
                try { raw.recycle() } catch (_: Throwable) { }
                return null
            }
            // v0.1.356: JPEG target — flatten alpha on white
            // (was black). Qualities/search unchanged.
            val flatBitmap = flattenOnWhite(bitmap)
            var low = 10
            var high = 95
            var bestBytes: ByteArray? = null
            // Binary search: fewer tries, same result.
            while (low <= high) {
                val mid = (low + high) / 2
                val bytes = ByteArrayOutputStream().use { stream ->
                    flatBitmap.compress(Bitmap.CompressFormat.JPEG, mid, stream)
                    stream.toByteArray()
                }
                if (bytes.isNotEmpty() && bytes.size <= targetBytes) {
                    bestBytes = bytes
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            // If nothing fit, use the lowest quality tried.
            val result = bestBytes ?: ByteArrayOutputStream().use { stream ->
                flatBitmap.compress(Bitmap.CompressFormat.JPEG, 10, stream)
                stream.toByteArray()
            }
            if (flatBitmap !== bitmap) flatBitmap.recycle()
            bitmap.recycle()
            if (result.isEmpty()) return null
            FileOutputStream(output).use { it.write(result) }
            if (output.length() != result.size.toLong()) {
                try { output.delete() } catch (_: Throwable) { }
                return null
            }
            output
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v0.1.131 (Batch 15): the COMPANION result for the Target
     * screen — WebP at the SAME target size, so the Target result
     * shows TWO boxes (JPEG + WebP) instead of one giant box.
     * Mirrors compressToTargetSize exactly (same 2048 downscale,
     * same binary search on quality 10..95, same "use the lowest
     * quality tried" fallback), except it encodes WebP
     * (Bitmap.CompressFormat.WEBP — lossy, works on all supported
     * APIs, same as compress()) instead of JPEG. Returns a ready
     * LevelResult (label "WebP Target <size>") with the quality
     * the binary search settled on, or null if WebP could not
     * shrink below the original. Does NOT change
     * compressToTargetSize.
     */
    fun compressWebpToTargetSize(
        input: File,
        output: File,
        targetBytes: Long
    ): LevelResult? {
        return try {
            val inputSize = input.length()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            var sample = 1
            val largest = maxOf(bounds.outWidth, bounds.outHeight)
            while (largest / sample > 2048) sample *= 2
            val raw = BitmapFactory.decodeFile(
                input.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            // v0.1.270 (C4): apply the EXIF rotation — same as
            // compressToTargetSize above. Only the decode changes;
            // the binary search / qualities / WebP format are
            // untouched.
            val bitmap = applyExifRotation(raw, input.absolutePath)
            if (bitmap == null) {
                try { raw.recycle() } catch (_: Throwable) { }
                return null
            }
            var low = 10
            var high = 95
            var bestBytes: ByteArray? = null
            var bestQuality = 10
            // Binary search: fewer tries, same result.
            while (low <= high) {
                val mid = (low + high) / 2
                val bytes = ByteArrayOutputStream().use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.WEBP, mid, stream)
                    stream.toByteArray()
                }
                if (bytes.isNotEmpty() && bytes.size <= targetBytes) {
                    bestBytes = bytes
                    bestQuality = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            // If nothing fit, use the lowest quality tried.
            val result = bestBytes ?: ByteArrayOutputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.WEBP, 10, stream)
                stream.toByteArray()
            }
            bitmap.recycle()
            if (result.isEmpty()) return null
            FileOutputStream(output).use { it.write(result) }
            val size = output.length()
            if (size != result.size.toLong() || size >= inputSize) {
                try { output.delete() } catch (_: Throwable) { }
                return null
            }
            val saving = ((inputSize - size) * 100 / inputSize).toInt()
            LevelResult(
                "WebP Target ${com.hakunaa.app.core.FileUtils.formatSize(targetBytes)}",
                Format.WEBP, bestQuality, output, size, saving
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Rotate [bitmap] by the EXIF orientation of [path] (0/90/180/270).
     * Returns the same bitmap when no rotation is needed; recycles the
     * input when a new rotated bitmap is created. Returns null only if
     * the rotation itself fails.
     * 2026-12-06 (audit I-H11): the full orientation — mirrored
     *  orientations 2, 4, 5, 7 are applied too, not just rotation. */
    private fun applyExifRotation(bitmap: Bitmap, path: String): Bitmap? {
        return FileUtils.applyExifOrientation(bitmap, path)
    }

    /**
     * Resize to fit inside [targetW] x [targetH], keeping the aspect
     * ratio. Returns true on success. Output is JPEG 90%.
     */
    fun resizeTo(input: File, output: File, targetW: Int, targetH: Int): Boolean {
        val outcome = resizeToOutcome(input, output, targetW, targetH)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [resizeTo] with the honest large-photo outcome
     *  (v0.1.364 M5): downscaling was already sampled; the
     *  no-downscale case (target at/above the photo) used to
     *  full-decode a 200 MP photo — now bounded, reported. */
    fun resizeToOutcome(
        input: File, output: File, targetW: Int, targetH: Int
    ): LargeOutcome {
        return try {
            // v0.1.260 (audit H6+H7): EXIF-aware decode so a portrait
            // photo saves upright, and scale to FIT inside the target
            // box (was an exact stretch to W×H — a landscape photo
            // resized to a portrait preset came out squashed).
            // v0.1.350 (memory): bounds first; when downscaling,
            // decode sampled (at/above the output size) instead
            // of full-decoding 108 MP.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return LargeOutcome.FAILED
            }
            val (dispW, dispH) = FileUtils.exifCorrectedDims(
                input.absolutePath, bounds.outWidth, bounds.outHeight
            )
            // v0.1.260 (audit L-I5): never upscale — a target bigger
            // than the photo (e.g. the 3072x6828 preset on a small
            // image) keeps the original size instead of blowing the
            // photo up. The scale is capped at 1.0.
            val scale = minOf(
                targetW.toFloat() / dispW, targetH.toFloat() / dispH, 1f
            )
            val newW = (dispW * scale).toInt().coerceAtLeast(1)
            val newH = (dispH * scale).toInt().coerceAtLeast(1)
            var reduced = false
            val bitmap = if (scale < 1f) {
                var sample = 1
                while (dispW / (sample * 2) >= newW &&
                    dispH / (sample * 2) >= newH
                ) sample *= 2
                // v0.1.364 (M5): a huge target (8192px) on a
                // 200 MP photo must not full-decode either —
                // the pixel cap wins, reported as reduced.
                while ((dispW / sample).toLong() *
                    (dispH / sample).toLong() > MAX_BITMAP_PIXELS
                ) sample *= 2
                decodeSampledWithExif(
                    input, maxOf(dispW, dispH) / sample
                ) ?: return largeFail(dispW.toLong() * dispH.toLong())
            } else {
                val decoded = decodeBoundedWithExif(input)
                    ?: return largeFail(dispW.toLong() * dispH.toLong())
                reduced = decoded.second
                decoded.first
            }
            // A bounded decode is smaller than the requested
            // size: keep its real dims, never upscale it back
            // to a fake full size.
            val outW = minOf(newW, bitmap.width)
            val outH = minOf(newH, bitmap.height)
            if (outW < newW || outH < newH) reduced = true
            val scaled = Bitmap.createScaledBitmap(bitmap, outW, outH, true)
            FileOutputStream(output).use { out ->
                // v0.1.356 (H2): transparent -> white, not black.
                compressJpegOnWhite(scaled, 90, out)
            }
            bitmap.recycle()
            scaled.recycle()
            when {
                !validOutput(output) ->
                    largeFail(dispW.toLong() * dispH.toLong())
                reduced -> LargeOutcome.REDUCED
                else -> LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /**
     * Fit to an aspect ratio (Puma's "Fit" / "Fit to social media"):
     * centre-crops the image to [aspectW]:[aspectH] (e.g. 1:1 for
     * Instagram, 9:16 for a story, 4:5 for a feed post). Returns
     * true on success. Output is JPEG 90%.
     */
    fun fitToAspect(input: File, output: File, aspectW: Int, aspectH: Int): Boolean {
        val outcome = fitToAspectOutcome(input, output, aspectW, aspectH)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [fitToAspect] with the honest large-photo outcome
     *  (v0.1.364 M5): a huge centre-crop region-decodes
     *  sampled instead of holding e.g. a 156 MP square. */
    fun fitToAspectOutcome(
        input: File, output: File, aspectW: Int, aspectH: Int
    ): LargeOutcome {
        return try {
            // v0.1.260 (audit H6): EXIF-aware so the saved photo
            // is upright, like the preview. v0.1.350 (memory):
            // crop rect from EXIF-corrected bounds, then region
            // decode ONLY that rect (full decode fallback).
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return LargeOutcome.FAILED
            }
            val (dispW, dispH) = FileUtils.exifCorrectedDims(
                input.absolutePath, bounds.outWidth, bounds.outHeight
            )
            val targetRatio = aspectW.toFloat() / aspectH
            val ratio = dispW.toFloat() / dispH
            val (cropW, cropH) = if (ratio > targetRatio) {
                // Too wide — cut the sides.
                val w = (dispH * targetRatio).toInt().coerceAtLeast(1)
                Pair(w, dispH)
            } else {
                // Too tall — cut top and bottom.
                val h = (dispW / targetRatio).toInt().coerceAtLeast(1)
                Pair(dispW, h)
            }
            val x = (dispW - cropW) / 2
            val y = (dispH - cropH) / 2
            val sample = sampleForPixels(cropW, cropH)
            val region = decodeRegionWithExif(
                input, android.graphics.Rect(x, y, x + cropW, y + cropH),
                sample
            )
            if (region != null) {
                FileOutputStream(output).use { out ->
                    compressJpegOnWhite(region, 90, out)
                }
                region.recycle()
                return if (!validOutput(output)) {
                    largeFail(cropW.toLong() * cropH.toLong())
                } else if (sample > 1) {
                    LargeOutcome.REDUCED
                } else {
                    LargeOutcome.FULL
                }
            }
            // Region decode unsupported: bounded whole decode,
            // crop rect scaled into the decoded bitmap.
            val (bitmap, reduced) = decodeBoundedWithExif(input)
                ?: return largeFail(dispW.toLong() * dispH.toLong())
            val sx = bitmap.width.toFloat() / dispW
            val sy = bitmap.height.toFloat() / dispH
            val cx = (x * sx).toInt().coerceIn(0, bitmap.width - 1)
            val cy = (y * sy).toInt().coerceIn(0, bitmap.height - 1)
            val cw = (cropW * sx).toInt().coerceIn(1, bitmap.width - cx)
            val ch = (cropH * sy).toInt().coerceIn(1, bitmap.height - cy)
            val cropped = Bitmap.createBitmap(bitmap, cx, cy, cw, ch)
            FileOutputStream(output).use { out ->
                compressJpegOnWhite(cropped, 90, out)
            }
            bitmap.recycle()
            cropped.recycle()
            if (!validOutput(output)) {
                largeFail(dispW.toLong() * dispH.toLong())
            } else if (reduced) {
                LargeOutcome.REDUCED
            } else {
                LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /**
     * Basic photo editing: brightness (-100..100), contrast
     * (0.5..2.0) and saturation (0..2.0). Returns true on success.
     * Output is JPEG 90%.
     */
    /** Tiled ColorMatrix draw (v0.1.350 memory): region-decode
     * strips and draw each through [paint] into the result —
     * peak is result + one strip, not source + result. Null =
     * region decode unsupported, caller falls back. */
    private fun drawTiledWithPaint(
        input: File,
        dispW: Int,
        dispH: Int,
        paint: Paint
    ): Bitmap? {
        val result = Bitmap.createBitmap(dispW, dispH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val stripRows = maxOf(1, (8 * 1024 * 1024) / maxOf(1, dispW))
        var y = 0
        while (y < dispH) {
            val rows = minOf(stripRows, dispH - y)
            val strip = decodeRegionWithExif(
                input, android.graphics.Rect(0, y, dispW, y + rows)
            )
            if (strip == null) {
                result.recycle()
                return null
            }
            canvas.drawBitmap(strip, 0f, y.toFloat(), paint)
            strip.recycle()
            y += rows
        }
        return result
    }

    private fun correctedDimsOf(input: File): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(input.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return FileUtils.exifCorrectedDims(
            input.absolutePath, bounds.outWidth, bounds.outHeight
        )
    }

    fun adjust(
        input: File,
        output: File,
        brightness: Float,
        contrast: Float,
        saturation: Float
    ): Boolean {
        return try {
            // 2026-12-06 (audit I-M7): EXIF-aware decode — the
            // raw decode saved flat/low-contrast photos sideways
            // (autoEnhance's flat-image fallback calls this).
            // Only the decode changes; the adjustments, JPEG 90
            // and format are untouched.
            val paint = Paint()
            val matrix = ColorMatrix()
            matrix.setSaturation(saturation)
            val adjust = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, brightness,
                    0f, contrast, 0f, 0f, brightness,
                    0f, 0f, contrast, 0f, brightness,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            matrix.postConcat(adjust)
            paint.colorFilter = ColorMatrixColorFilter(matrix)
            // v0.1.350 (memory): tiled strips first, old full
            // decode as fallback. Same matrix, same JPEG 90.
            val dims = correctedDimsOf(input)
            val tiled = if (dims != null) {
                try {
                    drawTiledWithPaint(input, dims.first, dims.second, paint)
                } catch (_: OutOfMemoryError) {
                    null
                }
            } else null
            if (tiled != null) {
                FileOutputStream(output).use { out ->
                    // v0.1.364 (M4): transparent -> white, not black.
                    compressJpegOnWhite(tiled, 90, out)
                }
                tiled.recycle()
                return validOutput(output)
            }
            val bitmap = FileUtils.decodeBitmapWithExif(input.absolutePath) ?: return false
            val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            Canvas(result).drawBitmap(bitmap, 0f, 0f, paint)
            FileOutputStream(output).use { out ->
                // v0.1.364 (M4): transparent -> white, not black.
                compressJpegOnWhite(result, 90, out)
            }
            bitmap.recycle()
            result.recycle()
            validOutput(output)
        } catch (_: Throwable) {
            false
        }
    }

    /** Full professional Adjust parameters (ImageEditActivity sliders).
     *  Ranges: exposure/brightness/highlights/shade/vibrance/
     *  temperature/tone -100..100; contrast/saturation 0.5..2.0;
     *  sharpness/fading/vignette/enhance/dehaze 0..100. */
    data class AdjustParams(
        var exposure: Float = 0f,
        var brightness: Float = 0f,
        var contrast: Float = 1f,
        var highlights: Float = 0f,
        var shade: Float = 0f,
        var saturation: Float = 1f,
        var vibrance: Float = 0f,
        var temperature: Float = 0f,
        var tone: Float = 0f,
        var sharpness: Float = 0f,
        var fading: Float = 0f,
        var vignette: Float = 0f,
        var enhance: Float = 0f,
        var dehaze: Float = 0f
    )

    /**
     * Full Adjust: every slider really changes the image.
     * Exposure/temperature scale the channels, brightness/contrast
     * shift around mid-grey, Tone is a gamma curve, Highlights/Shade
     * lift only bright/dark pixels, Fading lifts the blacks,
     * Saturation/Vibrance colour the image, Vignette darkens the
     * edges, Enhance/Dehaze add contrast + saturation pop, and
     * Sharpness is a 3x3 convolution. The linear tone curve is a
     * 256-entry lookup table per channel (fast even at full res);
     * only Sharpness needs a neighbour pass. Output is JPEG 90%.
     */
    /** In-memory Adjust: the exact same math as [adjustFull], Bitmap
     *  in/out, no file I/O. Used for the live preview
     *  (ImageEditActivity) so a slider move updates instantly instead
     *  of waiting on a JPEG write + file adjust + JPEG decode.
     *  The caller owns both bitmaps — recycle src and the result
     *  when done. (sharpen() recycles its own input internally.) */
    fun adjustBitmap(src: Bitmap, p: AdjustParams): Bitmap =
        adjustBitmapInternal(src, p, src.width, src.height, 0)

    /** [adjustBitmap] core. [globalW]/[globalH]/[offsetY] give
     * the strip's place in the full image so vignette math is
     * identical when adjustFull processes region-decoded strips
     * (v0.1.350 memory). */
    private fun adjustBitmapInternal(
        src: Bitmap,
        p: AdjustParams,
        globalW: Int,
        globalH: Int,
        offsetY: Int
    ): Bitmap {
        val w = src.width
        val h = src.height
        // v0.1.350 (memory): strip processing with ONE reusable
        // buffer (~4 MB) instead of a full w*h IntArray — a
        // 108 MP photo no longer needs src + 432 MB array +
        // result. Per-pixel math below is unchanged (global x/y
        // kept for vignette), so the result is identical.
        val stripRows = maxOf(1, (1024 * 1024) / maxOf(1, w))
        val pixels = IntArray(w * minOf(stripRows, h))
        val exposureScale = Math.pow(2.0, p.exposure / 100.0 * 1.5).toFloat()
        val effContrast = (p.contrast *
            (1f + p.enhance / 100f * 0.15f + p.dehaze / 100f * 0.25f)).coerceIn(0.3f, 3f)
        val effSat = (p.saturation *
            (1f + p.enhance / 100f * 0.15f + p.dehaze / 100f * 0.2f)).coerceIn(0f, 3f)
        val tempR = 1f + p.temperature / 100f * 0.15f
        val tempB = 1f - p.temperature / 100f * 0.15f
        val gamma = Math.pow(2.0, -p.tone / 100.0 * 0.5).toFloat()
        // Per-channel tone LUT: exposure + temperature + contrast
        // + brightness + gamma, all in one 256-entry table each.
        fun toneLut(scale: Float): IntArray {
            val lut = IntArray(256)
            for (v in 0..255) {
                var x = v * exposureScale * scale
                x = (x - 128f) * effContrast + 128f + p.brightness
                val n = (x / 255f).coerceIn(0f, 1f)
                lut[v] = (255f * Math.pow(n.toDouble(), gamma.toDouble()).toFloat())
                    .toInt().coerceIn(0, 255)
            }
            return lut
        }
        val lutR = toneLut(tempR)
        val lutG = toneLut(1f)
        val lutB = toneLut(tempB)
        val cx = globalW / 2f
        val cy = globalH / 2f
        val maxDist = cx * cx + cy * cy
        val hl = p.highlights / 100f
        val sh = p.shade / 100f
        val fade = p.fading / 100f
        val vib = p.vibrance / 100f
        val vig = p.vignette / 100f
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        var stripY = 0
        while (stripY < h) {
            val rows = minOf(stripRows, h - stripY)
            src.getPixels(pixels, 0, w, 0, stripY, w, rows)
            for (rowInStrip in 0 until rows) {
            val y = offsetY + stripY + rowInStrip
            val dy = y - cy
            for (x in 0 until w) {
                val idx = rowInStrip * w + x
                var r = lutR[(pixels[idx] shr 16) and 0xFF].toFloat()
                var g = lutG[(pixels[idx] shr 8) and 0xFF].toFloat()
                var b = lutB[pixels[idx] and 0xFF].toFloat()
                val lum = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
                if (hl != 0f) {
                    val wgt = (lum - 0.5f).coerceIn(0f, 1f) * 2f
                    val d = hl * wgt * 40f
                    r += d; g += d; b += d
                }
                if (sh != 0f) {
                    val wgt = (0.5f - lum).coerceIn(0f, 1f) * 2f
                    val d = sh * wgt * 40f
                    r += d; g += d; b += d
                }
                if (fade != 0f) {
                    r = r * (1f - fade * 0.25f) + fade * 32f
                    g = g * (1f - fade * 0.25f) + fade * 32f
                    b = b * (1f - fade * 0.25f) + fade * 32f
                }
                val avg = (r + g + b) / 3f
                val pixelSat = maxOf(r, g, b) - minOf(r, g, b)
                val s = effSat * (1f + vib * (1f - pixelSat / 255f))
                r = avg + (r - avg) * s
                g = avg + (g - avg) * s
                b = avg + (b - avg) * s
                if (vig != 0f) {
                    val dx = x - cx
                    val d2 = (dx * dx + dy * dy) / maxDist
                    val fall = 1f - vig * d2 * 1.2f
                    r *= fall; g *= fall; b *= fall
                }
                var ri = r.toInt().coerceIn(0, 255)
                var gi = g.toInt().coerceIn(0, 255)
                var bi = b.toInt().coerceIn(0, 255)
                // v0.1.364 (M4): Image Edit saves JPEG, which
                // has no alpha — a transparent PNG pixel used
                // to come out BLACK (its RGB is 0). Blend the
                // adjusted pixel over white by its alpha, the
                // same flatten every other JPEG save does.
                // Opaque pixels (every normal photo) are exact
                // as before; the preview shows the same white,
                // so preview and save agree.
                val alpha = pixels[idx] ushr 24
                if (alpha != 0xFF) {
                    val inv = 255 - alpha
                    ri = (ri * alpha + 255 * inv) / 255
                    gi = (gi * alpha + 255 * inv) / 255
                    bi = (bi * alpha + 255 * inv) / 255
                }
                pixels[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
            }
            result.setPixels(pixels, 0, w, 0, stripY, w, rows)
            stripY += rows
        }
        var out = result
        if (p.sharpness != 0f) out = sharpen(out, p.sharpness / 100f)
        return out
    }

    /** v0.1.363: outcome of [adjustFull] so the UI can say
     *  honestly what happened on extremely large photos. */
    enum class AdjustOutcome { FULL, REDUCED, FAILED, FAILED_TOO_LARGE }

    fun adjustFull(input: File, output: File, p: AdjustParams): AdjustOutcome {
        return try {
            // v0.1.359 (memory): NO full-resolution output bitmap
            // and NO full-decode retry on OOM. Adjusted strips are
            // streamed to a temp raw RGB file (peak = a few strips,
            // ~1 MP each, whatever the photo size: 12/48/108/200 MP
            // all cost the same RAM), then encoded by FFmpeg's
            // native MJPEG encoder at -q:v 2 with 4:4:4 chroma —
            // HIGHER quality than the old Bitmap JPEG 90 (which
            // also subsampled chroma), same dimensions, same
            // adjusted pixels; only the encoder/file size differ
            // (file can be larger). On OOM the strip size steps
            // down (lower-memory retry, never full decode); if
            // even that fails, return false so the existing
            // "Save failed" path shows — quality is never reduced
            // to make it fit. The old full-decode path remains
            // ONLY when region decode is unsupported AND the image
            // is small (<=16 MP, <=64 MB bitmap); a huge image
            // region decode cannot handle fails honestly instead
            // of allocating hundreds of MB.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                val (dispW, dispH) = FileUtils.exifCorrectedDims(
                    input.absolutePath, bounds.outWidth, bounds.outHeight
                )
                val pixels = dispW.toLong() * dispH.toLong()
                var stripPixels = 1024 * 1024
                var regionUnsupported = false
                while (true) {
                    try {
                        val streamed = adjustFullStreamed(
                            input, output, dispW, dispH, dispW, dispH, p, stripPixels
                        )
                        if (streamed == true) return AdjustOutcome.FULL
                        if (streamed == null) regionUnsupported = true
                        break
                    } catch (_: OutOfMemoryError) {
                        if (stripPixels <= 64 * 1024) break
                        stripPixels /= 4
                    }
                }
                // v0.1.363 (200 MP): the full-size FFmpeg frame
                // allocation fails around 200 MP (16000x12500
                // reproduced) even though strip RAM is small.
                // Instead of a plain failure, retry ONCE at a
                // reduced resolution capped near 90 MP (a size
                // proven to encode: 108 MP passes), sampling the
                // same adjusted strips. Quality parameters are
                // unchanged; only dimensions shrink, and the UI
                // tells the user. Normal photos never reach here.
                if (!regionUnsupported && pixels > 90L * 1000 * 1000) {
                    val scale = kotlin.math.sqrt(
                        (90.0 * 1000 * 1000) / pixels.toDouble()
                    )
                    val outW = maxOf(1, (dispW * scale).toInt())
                    val outH = maxOf(1, (dispH * scale).toInt())
                    var reducedStrips = 512 * 1024
                    while (true) {
                        try {
                            val reduced = adjustFullStreamed(
                                input, output, dispW, dispH, outW, outH,
                                p, reducedStrips
                            )
                            if (reduced == true) return AdjustOutcome.REDUCED
                            break
                        } catch (_: OutOfMemoryError) {
                            if (reducedStrips <= 64 * 1024) break
                            reducedStrips /= 4
                        }
                    }
                    return AdjustOutcome.FAILED_TOO_LARGE
                }
                if (regionUnsupported &&
                    pixels > 16L * 1024 * 1024
                ) {
                    return if (pixels > 90L * 1000 * 1000) {
                        AdjustOutcome.FAILED_TOO_LARGE
                    } else AdjustOutcome.FAILED
                }
                if (!regionUnsupported) {
                    return if (pixels > 90L * 1000 * 1000) {
                        AdjustOutcome.FAILED_TOO_LARGE
                    } else AdjustOutcome.FAILED
                }
            }
            val bitmap = FileUtils.decodeBitmapWithExif(input.absolutePath)
                ?: return AdjustOutcome.FAILED
            val result = adjustBitmap(bitmap, p)
            FileOutputStream(output).use { out ->
                // v0.1.364 (M4): transparent -> white, not black.
                compressJpegOnWhite(result, 90, out)
            }
            bitmap.recycle()
            result.recycle()
            if (validOutput(output)) AdjustOutcome.FULL
            else AdjustOutcome.FAILED
        } catch (_: OutOfMemoryError) {
            AdjustOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            AdjustOutcome.FAILED
        }
    }

    /** Streamed [adjustFull]: region-decode + adjust one strip
     *  at a time, write its exact RGB pixels to a temp raw file,
     *  then FFmpeg-encode that file (see [adjustFull]). Returns
     *  true/false for a completed attempt, or null when region
     *  decode is unsupported for this file (caller decides the
     *  small-image fallback). OutOfMemoryError propagates so the
     *  caller can retry with smaller strips. The temp raw file
     *  (W*H*3 bytes on disk, not RAM) is always deleted; if
     *  there is not enough free disk for it plus margin, fails
     *  honestly (false) rather than reducing quality. */
    private fun adjustFullStreamed(
        input: File,
        output: File,
        dispW: Int,
        dispH: Int,
        outW: Int,
        outH: Int,
        p: AdjustParams,
        stripPixels: Int
    ): Boolean? {
        val rawBytes = outW.toLong() * outH.toLong() * 3L
        val dir = output.parentFile ?: input.parentFile ?: return false
        try {
            if (dir.usableSpace in 1 until rawBytes + 16L * 1024 * 1024) {
                return false
            }
        } catch (_: Throwable) {
        }
        val raw = File(dir, "femilaa_adjust_raw_${System.nanoTime()}.rgb")
        try {
            // v0.1.363: outW/outH may be smaller than dispW/dispH
            // (reduced fallback). Output rows map back to source
            // rows; columns are sampled from the adjusted strip.
            // When out == disp this is the exact old behaviour.
            val stripRows = maxOf(1, stripPixels / maxOf(1, outW))
            val halo = if (p.sharpness != 0f) 1 else 0
            var regionUnsupported = false
            java.io.BufferedOutputStream(FileOutputStream(raw), 256 * 1024).use { out ->
                val rowPixels = IntArray(dispW)
                val rowBytes = ByteArray(outW * 3)
                var y = 0
                while (y < outH) {
                    val rows = minOf(stripRows, outH - y)
                    val srcTop = (y.toLong() * dispH / outH).toInt()
                    val srcBottom = minOf(
                        dispH.toLong(),
                        (((y + rows).toLong() * dispH) + outH - 1) / outH
                    ).toInt().coerceAtLeast(srcTop + 1)
                    val top = maxOf(0, srcTop - halo)
                    val bottom = minOf(dispH, srcBottom + halo)
                    val strip = decodeRegionWithExif(
                        input, android.graphics.Rect(0, top, dispW, bottom)
                    )
                    if (strip == null) {
                        regionUnsupported = true
                        break
                    }
                    val adjusted = adjustBitmapInternal(strip, p, dispW, dispH, top)
                    strip.recycle()
                    for (r in 0 until rows) {
                        val srcY = ((y + r).toLong() * dispH / outH).toInt()
                            .coerceIn(top, bottom - 1)
                        adjusted.getPixels(
                            rowPixels, 0, dispW, 0, srcY - top, dispW, 1
                        )
                        var bi = 0
                        for (xOut in 0 until outW) {
                            val px = rowPixels[
                                (xOut.toLong() * dispW / outW).toInt()
                                    .coerceIn(0, dispW - 1)
                            ]
                            rowBytes[bi++] = ((px shr 16) and 0xFF).toByte()
                            rowBytes[bi++] = ((px shr 8) and 0xFF).toByte()
                            rowBytes[bi++] = (px and 0xFF).toByte()
                        }
                        out.write(rowBytes)
                    }
                    adjusted.recycle()
                    y += rows
                }
            }
            if (regionUnsupported) return null
            if (!raw.exists() || raw.length() != rawBytes) return false
            val argv = arrayOf(
                "-y",
                "-f", "rawvideo",
                "-pix_fmt", "rgb24",
                "-s", "${outW}x${outH}",
                "-i", raw.absolutePath,
                "-frames:v", "1",
                "-c:v", "mjpeg",
                "-q:v", "2",
                "-pix_fmt", "yuvj444p",
                "-f", "image2",
                output.absolutePath
            )
            val session = FFmpegKit.executeWithArguments(argv)
            val ok = ReturnCode.isSuccess(session.returnCode) &&
                validOutput(output)
            if (!ok) {
                try { output.delete() } catch (_: Throwable) { }
                return false
            }
            // Verify the encoded file really is full-size.
            val ob = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(output.absolutePath, ob)
            if (ob.outWidth != outW || ob.outHeight != outH) {
                try { output.delete() } catch (_: Throwable) { }
                return false
            }
            return true
        } finally {
            try { raw.delete() } catch (_: Throwable) { }
        }
    }

    /** 3x3 sharpen: out = centre + amount * (4*centre - neighbours). */
    private fun sharpen(bitmap: Bitmap, amount: Float): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        // v0.1.350 (memory): strip processing with a 1-row halo
        // and reusable buffers instead of two full w*h arrays
        // (108 MP: ~864 MB saved). Same convolution, same edge
        // behaviour (border pixels copied unchanged).
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (w < 3 || h < 3) {
            val row = IntArray(w)
            for (y in 0 until h) {
                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
            bitmap.recycle()
            return out
        }
        val stripRows = maxOf(1, (1024 * 1024) / maxOf(1, w))
        val src = IntArray(w * (minOf(stripRows, h) + 2))
        val dst = IntArray(w * minOf(stripRows, h))
        var stripY = 0
        while (stripY < h) {
            val rows = minOf(stripRows, h - stripY)
            // Halo rows above/below the strip (clamped at edges;
            // edge rows are copied, never convolved).
            val haloTop = maxOf(0, stripY - 1)
            val haloRows = minOf(h, stripY + rows + 1) - haloTop
            bitmap.getPixels(src, 0, w, 0, haloTop, w, haloRows)
            // Start from a copy so border pixels stay unchanged.
            for (srow in 0 until rows) {
                System.arraycopy(
                    src, (stripY + srow - haloTop) * w, dst, srow * w, w
                )
            }
            for (srow in 0 until rows) {
            val y = stripY + srow
            if (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = (y - haloTop) * w + x
                val c = src[i]
                val up = src[i - w]
                val down = src[i + w]
                val left = src[i - 1]
                val right = src[i + 1]
                val r = ((c shr 16) and 0xFF) + (amount * (
                    4 * ((c shr 16) and 0xFF) -
                    ((up shr 16) and 0xFF) - ((down shr 16) and 0xFF) -
                    ((left shr 16) and 0xFF) - ((right shr 16) and 0xFF)
                )).toInt()
                val g = ((c shr 8) and 0xFF) + (amount * (
                    4 * ((c shr 8) and 0xFF) -
                    ((up shr 8) and 0xFF) - ((down shr 8) and 0xFF) -
                    ((left shr 8) and 0xFF) - ((right shr 8) and 0xFF)
                )).toInt()
                val b = (c and 0xFF) + (amount * (
                    4 * (c and 0xFF) -
                    (up and 0xFF) - (down and 0xFF) -
                    (left and 0xFF) - (right and 0xFF)
                )).toInt()
                dst[srow * w + x] = (0xFF shl 24) or
                    (r.coerceIn(0, 255) shl 16) or
                    (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
            }
            }
            }
            out.setPixels(dst, 0, w, 0, stripY, w, rows)
            stripY += rows
        }
        bitmap.recycle()
        return out
    }

    /**
     * Crop to a rectangle (in pixels, in the original image).
     * Returns true on success. Output is JPEG 92%.
     */
    fun crop(input: File, output: File, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        val outcome = cropOutcome(input, output, left, top, right, bottom)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [crop] with the honest large-photo outcome
     *  (v0.1.364 M5, DP Square's crop step included): a huge
     *  crop rect region-decodes sampled; the fallback decode
     *  is bounded and the rect scaled into it. */
    fun cropOutcome(
        input: File, output: File,
        left: Int, top: Int, right: Int, bottom: Int
    ): LargeOutcome {
        return try {
            // 2026-12-06 (audit I-H2): EXIF-aware decode — the
            // raw decode saved a portrait photo's crop sideways
            // (the crop rect comes from the EXIF-corrected
            // preview). Only the decode changes; the rect math,
            // JPEG 92 and format are untouched.
            // v0.1.350 (memory): clamp against EXIF-corrected
            // bounds and region-decode only the crop rect.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return LargeOutcome.FAILED
            }
            val (dispW, dispH) = FileUtils.exifCorrectedDims(
                input.absolutePath, bounds.outWidth, bounds.outHeight
            )
            val rl = left.coerceIn(0, dispW - 1)
            val rt = top.coerceIn(0, dispH - 1)
            val rw = (right - left).coerceIn(1, dispW - rl)
            val rh = (bottom - top).coerceIn(1, dispH - rt)
            val sample = sampleForPixels(rw, rh)
            val region = decodeRegionWithExif(
                input, android.graphics.Rect(rl, rt, rl + rw, rt + rh),
                sample
            )
            if (region != null) {
                FileOutputStream(output).use { out ->
                    // v0.1.356 (H2): transparent -> white.
                    compressJpegOnWhite(region, 92, out)
                }
                region.recycle()
                return if (!validOutput(output)) {
                    largeFail(rw.toLong() * rh.toLong())
                } else if (sample > 1) {
                    LargeOutcome.REDUCED
                } else {
                    LargeOutcome.FULL
                }
            }
            val (bitmap, reduced) = decodeBoundedWithExif(input)
                ?: return largeFail(dispW.toLong() * dispH.toLong())
            // 2026-12-06 (audit I-M4): clamp w/h against the
            // REMAINING pixels (width - l, height - t), not the
            // full bitmap. v0.1.364: the rect is first scaled
            // into the (possibly bounded) bitmap; at full size
            // the scale is 1 and values are exact as before.
            val sx = bitmap.width.toFloat() / dispW
            val sy = bitmap.height.toFloat() / dispH
            val l = (rl * sx).toInt().coerceIn(0, bitmap.width - 1)
            val t = (rt * sy).toInt().coerceIn(0, bitmap.height - 1)
            val w = (rw * sx).toInt().coerceIn(1, bitmap.width - l)
            val h = (rh * sy).toInt().coerceIn(1, bitmap.height - t)
            val cropped = Bitmap.createBitmap(bitmap, l, t, w, h)
            FileOutputStream(output).use { out ->
                compressJpegOnWhite(cropped, 92, out)
            }
            bitmap.recycle()
            cropped.recycle()
            if (!validOutput(output)) {
                largeFail(dispW.toLong() * dispH.toLong())
            } else if (reduced) {
                LargeOutcome.REDUCED
            } else {
                LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /** Rotate an image by [degrees] (90, 180, 270). */
    fun rotate(input: File, output: File, degrees: Float): Boolean {
        val outcome = rotateOutcome(input, output, degrees)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [rotate] with the honest large-photo outcome
     *  (v0.1.364 M5): a 200 MP rotate used to full-decode
     *  (~800 MB) plus a second rotated bitmap; now the
     *  decode is bounded and a reduced result is reported.
     *  Rotation and JPEG 92 are unchanged. */
    fun rotateOutcome(
        input: File, output: File, degrees: Float
    ): LargeOutcome {
        return try {
            // v0.1.270 (C4): EXIF-aware decode first — the user's
            // rotation in Color Correction is chosen on the upright
            // preview, so it must apply to the upright pixels, not
            // the raw stored ones. (No double rotation: the
            // output carries no EXIF tag.)
            val (bitmap, reduced) = decodeBoundedWithExif(input)
                ?: return largeFail(pixelCountOf(input))
            val matrix = Matrix()
            matrix.postRotate(degrees)
            val rotated = try {
                Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                )
            } catch (_: OutOfMemoryError) {
                // The rotated copy did not fit beside the
                // source: report honestly instead of crashing.
                bitmap.recycle()
                return LargeOutcome.FAILED_TOO_LARGE
            }
            FileOutputStream(output).use { out ->
                // v0.1.356 (H2): transparent -> white, not black.
                compressJpegOnWhite(rotated, 92, out)
            }
            bitmap.recycle()
            rotated.recycle()
            if (!validOutput(output)) {
                largeFail(pixelCountOf(input))
            } else if (reduced) {
                LargeOutcome.REDUCED
            } else {
                LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /** One compression level's real result (Smart Compress). */
    data class LevelResult(
        val label: String,
        val format: Format,
        val quality: Int,
        val file: File,
        val size: Long,
        val savingPercent: Int
    )

    /**
     * Smart results for a CHOSEN quality: try that quality in the
     * ORIGINAL format only — a JPG stays a JPG, a WebP stays a
     * WebP (never auto-converted). PNG/TIFF/BMP/AVIF inputs shrink
     * via JPEG. Returns the result only if it is smaller than the
     * original, smallest first. Nothing bigger than the original
     * is ever returned.
     */
    fun compressAtQuality(
        input: File,
        outputBase: File,
        quality: Int,
        // Small-file downscale by default (v0.1.126 — restores the
        // old build): the photo is decoded at most 2048 px, so a
        // 3456x4608 camera photo compresses to a small file again
        // instead of 1.1 MB at full resolution. HD and WebP keep
        // their own full-res paths (compressHd / compressWebpLevels).
        maxDimension: Int = 2048
    ): List<LevelResult> {
        val inputSize = input.length()
        // FORMAT-AWARE: same rule as compressAllLevels.
        val format = when (formatOf(input)) {
            Format.JPEG -> Format.JPEG
            Format.WEBP -> Format.WEBP
            Format.PNG, Format.TIFF, Format.BMP, Format.AVIF,
            Format.GIF, Format.HEIC -> Format.JPEG
        }
        val label = if (format == Format.WEBP) "WebP $quality%" else "JPEG $quality%"
        val candidate = File(
            outputBase.parent,
            "${outputBase.nameWithoutExtension}_q${quality}_${format.extension}.${format.extension}"
        )
        val ok = compress(input, candidate, quality, format, maxDimension)
        if (!ok || !candidate.exists()) {
            try { candidate.delete() } catch (_: Throwable) { }
            return emptyList()
        }
        val size = candidate.length()
        if (size <= 0L || size >= inputSize) {
            try { candidate.delete() } catch (_: Throwable) { }
            return emptyList()
        }
        val saving = ((inputSize - size) * 100 / inputSize).toInt()
        return listOf(LevelResult(label, format, quality, candidate, size, saving))
    }

    /**
     * v0.1.131 (Batch 15): the COMPANION result for the Quality
     * screen — the same chosen quality in an EXPLICIT format
     * (JPEG or WebP), so the Quality result shows TWO boxes
     * (JPEG + WebP) instead of one giant box. Mirrors
     * compressAtQuality exactly, except the format is given by
     * the caller instead of taken from the input. Same 2048
     * downscale, same "smaller than original or nothing" rule.
     * Does NOT change compressAtQuality or any other function.
     */
    fun compressAtQualityFormat(
        input: File,
        outputBase: File,
        quality: Int,
        format: Format,
        maxDimension: Int = 2048
    ): List<LevelResult> {
        val inputSize = input.length()
        val label = if (format == Format.WEBP) "WebP $quality%" else "JPEG $quality%"
        val candidate = File(
            outputBase.parent,
            "${outputBase.nameWithoutExtension}_q${quality}_${format.extension}.${format.extension}"
        )
        val ok = compress(input, candidate, quality, format, maxDimension)
        if (!ok || !candidate.exists()) {
            try { candidate.delete() } catch (_: Throwable) { }
            return emptyList()
        }
        val size = candidate.length()
        if (size <= 0L || size >= inputSize) {
            try { candidate.delete() } catch (_: Throwable) { }
            return emptyList()
        }
        val saving = ((inputSize - size) * 100 / inputSize).toInt()
        return listOf(LevelResult(label, format, quality, candidate, size, saving))
    }

    /**
     * "Better Compress with WebP" results: WebP at SEVERAL quality
     * levels (95 / 85 / 75 / 70 / 60), all smaller than the original,
     * smallest first. The WebP window shows all of them so the user
     * picks the quality/size they want — not just one result.
     * Nothing bigger than the original is ever returned.
     */
    fun compressWebpLevels(input: File, outputBase: File): List<LevelResult> {
        val inputSize = input.length()
        val results = mutableListOf<LevelResult>()
        // v0.1.141 (Batch 25): FIVE levels now — WebP 75% added
        // (user-approved mockup: 5 boxes like Smart, WebP 60 /
        // 70 / 75 / 85 / 95). Sizes are computed per image, never
        // hardcoded.
        // v0.1.350 (memory): one decode for all five levels.
        val bitmap = decodeSampledWithExif(input, 2048)
            ?: return emptyList()
        for (quality in listOf(95, 85, 75, 70, 60)) {
            val candidate = File(
                outputBase.parent,
                "${outputBase.nameWithoutExtension}_webp_q$quality.webp"
            )
            // Downscale like Smart (v0.1.127): the old build's
            // small files. Full-res WebP (v0.1.124-126) gave
            // 664 KB at 60% while Smart JPEG gave 97 KB.
            val ok = encodeBitmap(bitmap, candidate, quality, Format.WEBP)
            if (!ok || !candidate.exists()) {
                try { candidate.delete() } catch (_: Throwable) { }
                continue
            }
            val size = candidate.length()
            if (size in 1 until inputSize) {
                val saving = ((inputSize - size) * 100 / inputSize).toInt()
                results.add(
                    LevelResult("WebP $quality%", Format.WEBP, quality, candidate, size, saving)
                )
            } else {
                try { candidate.delete() } catch (_: Throwable) { }
            }
        }
        bitmap.recycle()
        return results.sortedBy { it.size }
    }

    /**
     * HD Compress: full resolution, visually lossless. Tries JPEG 95
     * then JPEG 90 (WebP 95 then 90 for WebP inputs; JPEG for PNG /
     * TIFF / BMP / AVIF inputs) and returns the SMALLEST result that
     * is smaller than the original — one result only.
     *
     * The old HD tried JPEG 95 alone, which almost never shrinks an
     * already-compressed camera photo — so HD always answered
     * "Already optimized" and looked totally broken. The ladder
     * gives it a real chance while staying at full resolution.
     */
    fun compressHd(input: File, outputBase: File): List<LevelResult> {
        val inputSize = input.length()
        val format = when (formatOf(input)) {
            Format.JPEG -> Format.JPEG
            Format.WEBP -> Format.WEBP
            Format.PNG, Format.TIFF, Format.BMP, Format.AVIF,
            Format.GIF, Format.HEIC -> Format.JPEG
        }
        var best: LevelResult? = null
        // v0.1.350 (memory): one full-res decode for both
        // qualities (was two 108 MP decodes). Same ladder.
        val bitmap = decodeSampledWithExif(input, 10000)
            ?: return emptyList()
        for (quality in listOf(95, 90)) {
            val candidate = File(
                outputBase.parent,
                "${outputBase.nameWithoutExtension}_hd_q$quality.${format.extension}"
            )
            val ok = encodeBitmap(bitmap, candidate, quality, format)
            if (!ok || !candidate.exists()) {
                try { candidate.delete() } catch (_: Throwable) { }
                continue
            }
            val size = candidate.length()
            if (size in 1 until inputSize) {
                val saving = ((inputSize - size) * 100 / inputSize).toInt()
                val label = if (format == Format.WEBP) "WebP $quality%" else "JPEG $quality%"
                val r = LevelResult(label, format, quality, candidate, size, saving)
                if (best == null || size < best.size) {
                    best?.file?.let { try { it.delete() } catch (_: Throwable) { } }
                    best = r
                } else {
                    try { candidate.delete() } catch (_: Throwable) { }
                }
            } else {
                try { candidate.delete() } catch (_: Throwable) { }
            }
        }
        bitmap.recycle()
        return best?.let { listOf(it) } ?: emptyList()
    }

    /**
     * v0.1.131 (Batch 15): the COMPANION result for the HD screen
     * — the HD ladder (qualities 95 then 90, FULL resolution
     * 10000, smallest smaller-than-original) in an EXPLICIT
     * format (JPEG or WebP), so the HD result shows TWO boxes
     * (JPEG + WebP) instead of one giant box. Mirrors compressHd
     * exactly, except the format is given by the caller. The HD
     * WebP is full-res and high quality — HD is NEVER
     * downscaled. Does NOT change compressHd.
     */
    fun compressHdCompanion(
        input: File,
        outputBase: File,
        format: Format
    ): List<LevelResult> {
        val inputSize = input.length()
        var best: LevelResult? = null
        // v0.1.350 (memory): one decode for both qualities.
        val bitmap = decodeSampledWithExif(input, 10000)
            ?: return emptyList()
        for (quality in listOf(95, 90)) {
            val candidate = File(
                outputBase.parent,
                "${outputBase.nameWithoutExtension}_hd_${format.extension}_q$quality.${format.extension}"
            )
            val ok = encodeBitmap(bitmap, candidate, quality, format)
            if (!ok || !candidate.exists()) {
                try { candidate.delete() } catch (_: Throwable) { }
                continue
            }
            val size = candidate.length()
            if (size in 1 until inputSize) {
                val saving = ((inputSize - size) * 100 / inputSize).toInt()
                val label = if (format == Format.WEBP) "WebP $quality%" else "JPEG $quality%"
                val r = LevelResult(label, format, quality, candidate, size, saving)
                if (best == null || size < best.size) {
                    best?.file?.let { try { it.delete() } catch (_: Throwable) { } }
                    best = r
                } else {
                    try { candidate.delete() } catch (_: Throwable) { }
                }
            } else {
                try { candidate.delete() } catch (_: Throwable) { }
            }
        }
        bitmap.recycle()
        return best?.let { listOf(it) } ?: emptyList()
    }

    /** Smallest this photo can be (JPEG quality 10, downscaled to
     *  2048px like Target — v0.1.260, audit L-I7: the old comment
     *  said "full resolution", but the code passes maxDimension
     *  2048 and the inner comment says the same. The code is right;
     *  the comment was stale, so the comment is fixed, not the code. */
    fun minPossibleSize(input: File): Long {
        return try {
            val out = File(input.parent, "femilaa_min_${System.currentTimeMillis()}.jpg")
            // Same downscale as Target (v0.1.126): the smallest the
            // photo can be is the downscaled JPEG-10 size.
            val ok = compress(input, out, 10, Format.JPEG, 2048)
            val size = if (ok && out.exists()) out.length() else Long.MAX_VALUE
            try { out.delete() } catch (_: Throwable) { }
            size
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }

    /**
     * Smart Compress: try every level in the ORIGINAL format and
     * return ALL results smaller than the original, smallest first.
     * FIVE levels (v0.1.123 — was 3): the caller shows them with
     * real sizes and lets the user pick one to save. Nothing bigger
     * than the original is returned.
     */
    fun compressAllLevels(
        input: File,
        outputBase: File,
        // Small-file downscale by default (v0.1.126 — restores the
        // old build): 2048 decodes a 3456x4608 photo at 864x1152,
        // so Smart gives small files again. Pass 10000 for the
        // full-size variation. NOT a fixed size target — the result
        // adapts to each photo.
        maxDimension: Int = 2048
    ): List<LevelResult> {
        val inputSize = input.length()
        val attempts = when (formatOf(input)) {
            Format.JPEG -> listOf(
                Triple(95, Format.JPEG, "JPEG 95%"),
                Triple(85, Format.JPEG, "JPEG 85%"),
                Triple(75, Format.JPEG, "JPEG 75%"),
                Triple(70, Format.JPEG, "JPEG 70%"),
                Triple(60, Format.JPEG, "JPEG 60%")
            )
            Format.WEBP -> listOf(
                Triple(95, Format.WEBP, "WebP 95%"),
                Triple(85, Format.WEBP, "WebP 85%"),
                Triple(75, Format.WEBP, "WebP 75%"),
                Triple(70, Format.WEBP, "WebP 70%"),
                Triple(60, Format.WEBP, "WebP 60%")
            )
            Format.PNG, Format.TIFF, Format.BMP, Format.AVIF -> listOf(
                Triple(100, Format.PNG, "PNG"),
                Triple(95, Format.JPEG, "JPEG 95%"),
                Triple(85, Format.JPEG, "JPEG 85%"),
                Triple(70, Format.JPEG, "JPEG 70%"),
                Triple(60, Format.JPEG, "JPEG 60%")
            )
            Format.GIF, Format.HEIC -> listOf(
                Triple(95, Format.JPEG, "JPEG 95%"),
                Triple(85, Format.JPEG, "JPEG 85%"),
                Triple(75, Format.JPEG, "JPEG 75%"),
                Triple(70, Format.JPEG, "JPEG 70%"),
                Triple(60, Format.JPEG, "JPEG 60%")
            )
        }
        val results = mutableListOf<LevelResult>()
        // v0.1.350 (memory): one decode for every level.
        val bitmap = decodeSampledWithExif(input, maxDimension)
            ?: return emptyList()
        for ((quality, format, label) in attempts) {
            val candidate = File(
                outputBase.parent,
                "${outputBase.nameWithoutExtension}_${label.replace(" ", "_").replace("%", "")}.${format.extension}"
            )
            // [maxDimension] resolution (v0.1.126): the caller picks
            // the variation — 2048 for the small-file ladder (the
            // old build's super results), 10000 for full size.
            // WebP is separate (its own window, own full-res
            // ladder), so no cross-format comparison happens here.
            val ok = encodeBitmap(bitmap, candidate, quality, format)
            if (!ok || !candidate.exists()) {
                try { candidate.delete() } catch (_: Throwable) { }
                continue
            }
            val size = candidate.length()
            if (size in 1 until inputSize) {
                val saving = ((inputSize - size) * 100 / inputSize).toInt()
                results.add(LevelResult(label, format, quality, candidate, size, saving))
            } else {
                try { candidate.delete() } catch (_: Throwable) { }
            }
        }
        bitmap.recycle()
        return results.sortedBy { it.size }
    }

    /**
     * The "Best" result (v0.1.124) is NOT the smallest — the smallest
     * is the LOWEST quality and looks bad. "Best" is the highest-
     * quality result whose file is still close to the smallest
     * (within 2x), i.e. the quality + size BALANCED one. The
     * smallest keeps its own label, "Smaller". Returns null for
     * an empty list.
     */
    fun balancedBest(results: List<LevelResult>): LevelResult? {
        if (results.isEmpty()) return null
        val smallest = results.minByOrNull { it.size } ?: return null
        val limit = smallest.size * 2
        return results.filter { it.size <= limit }.maxByOrNull { it.quality }
            ?: smallest
    }

    /**
     * Auto Enhance (one tap): stretch the photo's own brightness
     * range (1st..99th percentile, outliers ignored) to full black
     * .. white and lift saturation a little. Reuses the same
     * ColorMatrix path as adjust(). No new library, no new file
     * format — output is JPEG 92%.
     */
    fun autoEnhance(input: File, output: File): Boolean {
        return try {
            // v0.1.350 (memory): histogram from a sampled decode
            // (levels don't need full res) instead of decoding
            // 108 MP first; the draw below is tiled.
            val dims = correctedDimsOf(input) ?: return false
            val small = decodeSampledWithExif(input, 512) ?: return false
            val pixels = IntArray(small.width * small.height)
            small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
            small.recycle()
            val hist = IntArray(256)
            for (p in pixels) {
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                hist[(r * 30 + g * 59 + b * 11) / 100]++
            }
            val total = pixels.size.toLong()
            val edge = (total / 100).coerceAtLeast(1)
            var lo = 0
            var acc = 0L
            while (lo < 255 && acc < edge) { acc += hist[lo]; lo++ }
            var hi = 255
            acc = 0L
            while (hi > 0 && acc < edge) { acc += hist[hi]; hi-- }
            if (hi - lo < 16) {
                // Already well spread — just a light touch.
                return adjust(input, output, 0f, 1f, 1.1f)
            }
            val contrast = (255f / (hi - lo).toFloat()).coerceIn(1f, 2f)
            val brightness = (-lo.toFloat() * contrast).coerceIn(-100f, 100f)
            val paint = Paint()
            val matrix = ColorMatrix()
            matrix.setSaturation(1.1f)
            matrix.postConcat(ColorMatrix(floatArrayOf(
                contrast, 0f, 0f, 0f, brightness,
                0f, contrast, 0f, 0f, brightness,
                0f, 0f, contrast, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            )))
            paint.colorFilter = ColorMatrixColorFilter(matrix)
            val tiled = try {
                drawTiledWithPaint(input, dims.first, dims.second, paint)
            } catch (_: OutOfMemoryError) {
                null
            }
            if (tiled != null) {
                FileOutputStream(output).use { out ->
                    // v0.1.364 (M4): transparent -> white, not black.
                    compressJpegOnWhite(tiled, 92, out)
                }
                tiled.recycle()
                return validOutput(output)
            }
            val bitmap = FileUtils.decodeBitmapWithExif(input.absolutePath) ?: return false
            val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            Canvas(result).drawBitmap(bitmap, 0f, 0f, paint)
            FileOutputStream(output).use { out ->
                // v0.1.364 (M4): transparent -> white, not black.
                compressJpegOnWhite(result, 92, out)
            }
            bitmap.recycle()
            result.recycle()
            validOutput(output)
        } catch (_: Throwable) {
            false
        }
    }

    /** Outer area of a DP Crop: what fills the corners outside
     *  the circle (Circle) or the bands around the fitted photo
     *  (Square). BLUR is the default — the photo's own blurred
     *  colours. TRANSPARENT leaves the area transparent and saves
     *  as PNG (v0.1.260, audit M-I4 — Square used to fill white
     *  and save JPEG). Square now crops to the dragged frame
     *  first (DpAdjustActivity) and then fits that crop with
     *  dpSquare, so the outer area still applies. */
    enum class DpBackground { BLUR, COLOR, TRANSPARENT }

    /** Cheap, good-looking blur: downscale to ~32px on the short
     *  side, then upscale with bilinear filtering. No RenderScript,
     *  no new library. */
    private fun blurredBackground(bitmap: Bitmap, outW: Int, outH: Int): Bitmap {
        val smallH = (32f * outH / outW).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bitmap, 32, smallH, true)
        val blurred = Bitmap.createScaledBitmap(small, outW, outH, true)
        small.recycle()
        return blurred
    }

    /** Composite a square photo into a circle on a square canvas
     *  with the chosen outer area. Returns the composited bitmap
     *  (caller recycles it). */
    private fun renderCircleOnBackground(
        square: Bitmap,
        background: DpBackground,
        color: Int
    ): Bitmap {
        val size = square.width
        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        when (background) {
            DpBackground.BLUR -> {
                val bg = blurredBackground(square, size, size)
                canvas.drawBitmap(bg, 0f, 0f, null)
                bg.recycle()
            }
            DpBackground.COLOR -> canvas.drawColor(color)
            DpBackground.TRANSPARENT -> { /* leave transparent */ }
        }
        val path = Path()
        path.addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW)
        canvas.clipPath(path)
        canvas.drawBitmap(square, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG))
        return result
    }

    /** Save a composited circle bitmap: PNG when transparent,
     *  JPG 92 otherwise (smaller than PNG). */
    private fun saveCircleBitmap(result: Bitmap, output: File, background: DpBackground): Boolean {
        return try {
            if (background == DpBackground.TRANSPARENT) {
                FileOutputStream(output).use { out ->
                    result.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            } else {
                FileOutputStream(output).use { out ->
                    result.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
            }
            validOutput(output)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * DP Crop — Circle: centre-square the photo, mask it to a
     * circle, composite it on a square canvas with the chosen
     * outer area (Blur / Color / Transparent). [maxDim] caps the
     * decode for previews (v0.1.260, audit M-I6 — previews are
     * small, so the render need not be full-res); 0 = full-res.
     */
    fun dpCircle(input: File, output: File, background: DpBackground, color: Int, maxDim: Int = 0): Boolean {
        val outcome = dpCircleOutcome(input, output, background, color, maxDim)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [dpCircle] with the honest large-photo outcome
     *  (v0.1.364 M5): a huge centre square region-decodes
     *  sampled instead of holding two ~156 MP bitmaps. A
     *  capped preview ([maxDim] > 0) is FULL by definition —
     *  the cap is the caller's choice, not a reduction. */
    fun dpCircleOutcome(
        input: File, output: File,
        background: DpBackground, color: Int, maxDim: Int = 0
    ): LargeOutcome {
        return try {
            // v0.1.350 (memory): full-res path region-decodes
            // only the centre square; capped previews keep the
            // old sampled decode.
            if (maxDim == 0) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(input.absolutePath, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    val (dispW, dispH) = FileUtils.exifCorrectedDims(
                        input.absolutePath, bounds.outWidth, bounds.outHeight
                    )
                    val size = minOf(dispW, dispH)
                    val x = (dispW - size) / 2
                    val y = (dispH - size) / 2
                    val sample = sampleForPixels(size, size)
                    val square = decodeRegionWithExif(
                        input, android.graphics.Rect(x, y, x + size, y + size),
                        sample
                    )
                    if (square != null) {
                        val result = renderCircleOnBackground(square, background, color)
                        val ok = saveCircleBitmap(result, output, background)
                        square.recycle()
                        result.recycle()
                        return when {
                            !ok -> largeFail(size.toLong() * size.toLong())
                            sample > 1 -> LargeOutcome.REDUCED
                            else -> LargeOutcome.FULL
                        }
                    }
                }
            }
            val decoded = if (maxDim > 0) {
                FileUtils.decodeBitmapWithExif(
                    input.absolutePath, maxDim
                )?.let { it to false }
            } else {
                decodeBoundedWithExif(input)
            } ?: return largeFail(pixelCountOf(input))
            val bitmap = decoded.first
            val size = minOf(bitmap.width, bitmap.height)
            val x = (bitmap.width - size) / 2
            val y = (bitmap.height - size) / 2
            val square = Bitmap.createBitmap(bitmap, x, y, size, size)
            val result = renderCircleOnBackground(square, background, color)
            val ok = saveCircleBitmap(result, output, background)
            bitmap.recycle()
            square.recycle()
            result.recycle()
            when {
                !ok -> largeFail(pixelCountOf(input))
                decoded.second -> LargeOutcome.REDUCED
                else -> LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /** DP Crop — Circle from a CHOSEN square rect (crop activity):
     *  crop the [left, top, size] square, mask it to a circle,
     *  composite with the chosen outer area. */
    fun dpCircleRect(
        input: File,
        output: File,
        left: Int,
        top: Int,
        size: Int,
        background: DpBackground,
        color: Int
    ): Boolean {
        val outcome = dpCircleRectOutcome(
            input, output, left, top, size, background, color
        )
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [dpCircleRect] with the honest large-photo outcome
     *  (v0.1.364 M5): the chosen square region-decodes
     *  sampled when it is huge; the fallback decode is
     *  bounded and the rect scaled into it. */
    fun dpCircleRectOutcome(
        input: File,
        output: File,
        left: Int,
        top: Int,
        size: Int,
        background: DpBackground,
        color: Int
    ): LargeOutcome {
        return try {
            // v0.1.350 (memory): region-decode the chosen square
            // only; bounded fallback below.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                val (dispW, dispH) = FileUtils.exifCorrectedDims(
                    input.absolutePath, bounds.outWidth, bounds.outHeight
                )
                val s = size.coerceIn(1, minOf(dispW, dispH))
                val l = left.coerceIn(0, dispW - s)
                val t = top.coerceIn(0, dispH - s)
                val sample = sampleForPixels(s, s)
                val square = decodeRegionWithExif(
                    input, android.graphics.Rect(l, t, l + s, t + s),
                    sample
                )
                if (square != null) {
                    val result = renderCircleOnBackground(square, background, color)
                    val ok = saveCircleBitmap(result, output, background)
                    square.recycle()
                    result.recycle()
                    return when {
                        !ok -> largeFail(s.toLong() * s.toLong())
                        sample > 1 -> LargeOutcome.REDUCED
                        else -> LargeOutcome.FULL
                    }
                }
            }
            val (bitmap, reduced) = decodeBoundedWithExif(input)
                ?: return largeFail(pixelCountOf(input))
            // Scale the chosen rect into the bounded bitmap
            // (scale 1 at full size — exact old values).
            val dims = correctedDimsOf(input)
            val sx = if (dims != null) {
                bitmap.width.toFloat() / dims.first
            } else 1f
            val sy = if (dims != null) {
                bitmap.height.toFloat() / dims.second
            } else 1f
            val s = (size * minOf(sx, sy)).toInt()
                .coerceIn(1, minOf(bitmap.width, bitmap.height))
            val l = (left * sx).toInt().coerceIn(0, bitmap.width - s)
            val t = (top * sy).toInt().coerceIn(0, bitmap.height - s)
            val square = Bitmap.createBitmap(bitmap, l, t, s, s)
            val result = renderCircleOnBackground(square, background, color)
            val ok = saveCircleBitmap(result, output, background)
            bitmap.recycle()
            square.recycle()
            result.recycle()
            when {
                !ok -> largeFail(pixelCountOf(input))
                reduced -> LargeOutcome.REDUCED
                else -> LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /**
     * DP Crop — Square: the WHOLE photo is fitted (contained,
     *  nothing cropped) inside a square canvas, with the chosen
     *  outer area filling the bands (Blur = the photo's own blurred
     *  colours, Color = a solid colour, Transparent = left
     *  transparent and saved as PNG — v0.1.260, audit M-I4: it
     *  used to fill white and save JPEG). JPG 92 otherwise.
     *  [maxDim] caps the decode for previews (v0.1.260, audit
     *  M-I6); 0 = full-res.
     */
    fun dpSquare(input: File, output: File, background: DpBackground, color: Int, maxDim: Int = 0): Boolean {
        val outcome = dpSquareOutcome(input, output, background, color, maxDim)
        return outcome == LargeOutcome.FULL ||
            outcome == LargeOutcome.REDUCED
    }

    /** [dpSquare] with the honest large-photo outcome
     *  (v0.1.364 M5): the square canvas is longest-side
     *  squared, so the decode is bounded by the CANVAS
     *  pixels, not just the photo pixels — a 200 MP photo
     *  (or a very wide one) no longer allocates a giant
     *  canvas beside a giant bitmap. */
    fun dpSquareOutcome(
        input: File, output: File,
        background: DpBackground, color: Int, maxDim: Int = 0
    ): LargeOutcome {
        return try {
            val decoded = if (maxDim > 0) {
                FileUtils.decodeBitmapWithExif(
                    input.absolutePath, maxDim
                )?.let { it to false }
            } else {
                val dims = correctedDimsOf(input)
                val longest = if (dims != null) {
                    maxOf(dims.first, dims.second)
                } else 0
                if (longest.toLong() * longest.toLong() >
                    MAX_BITMAP_PIXELS
                ) {
                    val capSide = kotlin.math.sqrt(
                        MAX_BITMAP_PIXELS.toDouble()
                    ).toInt().coerceAtLeast(1)
                    decodeSampledWithExif(input, capSide)
                        ?.let { it to true }
                } else {
                    decodeBoundedWithExif(input)
                }
            } ?: return largeFail(pixelCountOf(input))
            val bitmap = decoded.first
            val size = maxOf(bitmap.width, bitmap.height)
            val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            when (background) {
                DpBackground.BLUR -> {
                    val bg = blurredBackground(bitmap, size, size)
                    canvas.drawBitmap(bg, 0f, 0f, null)
                    bg.recycle()
                }
                DpBackground.COLOR -> canvas.drawColor(color)
                // v0.1.260 (audit M-I4): leave transparent — the
                // old white fill + JPEG made "Transparent" a lie.
                DpBackground.TRANSPARENT -> { /* leave transparent */ }
            }
            // Fit the whole photo inside, centred.
            val fitScale = minOf(
                size.toFloat() / bitmap.width,
                size.toFloat() / bitmap.height
            )
            val fitW = (bitmap.width * fitScale).toInt().coerceAtLeast(1)
            val fitH = (bitmap.height * fitScale).toInt().coerceAtLeast(1)
            // v0.1.350 (memory): draw scaled straight onto the
            // canvas — no extra full-size fitted copy.
            canvas.drawBitmap(
                bitmap, null,
                android.graphics.RectF(
                    (size - fitW) / 2f, (size - fitH) / 2f,
                    (size + fitW) / 2f, (size + fitH) / 2f
                ),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            // v0.1.260 (audit M-I4): PNG when transparent (JPEG
            // cannot hold transparency — it would turn black).
            if (background == DpBackground.TRANSPARENT) {
                FileOutputStream(output).use { out ->
                    result.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            } else {
                FileOutputStream(output).use { out ->
                    result.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
            }
            bitmap.recycle()
            result.recycle()
            when {
                !validOutput(output) -> largeFail(pixelCountOf(input))
                decoded.second -> LargeOutcome.REDUCED
                else -> LargeOutcome.FULL
            }
        } catch (_: OutOfMemoryError) {
            LargeOutcome.FAILED_TOO_LARGE
        } catch (_: Throwable) {
            LargeOutcome.FAILED
        }
    }

    /**
     * Remove Metadata — WITHOUT re-encoding (v0.1.121 fix).
     *
     * The old version decoded the photo and re-encoded it at JPEG
     * 95%, which made most photos BIGGER (a camera JPEG at ~85
     * re-encoded at 95 grows) — the reported bug. This version
     * removes the metadata segments from the file bytes and copies
     * the image data verbatim, so the output is NEVER bigger than
     * the original — only smaller (by the size of the removed
     * metadata), or exactly equal when there is none.
     *
     * JPEG: drops APP1 EXIF/XMP, APP13 (IPTC/thumbnail), COM
     * comments, JFXX/MP-Extension thumbnails and trailing data
     * after EOI. PNG: drops text/time/eXIf and unknown/private
     * chunks, keeping critical + colour/animation chunks. WebP:
     * drops the EXIF and XMP chunks from the RIFF container (and
     * clears the VP8X EXIF/XMP flags). Anything
     * else falls back to a re-encode that is only kept when it is
     * not bigger than the original.
     *
     * v0.1.260 (audit H11): the orientation tag alone is KEPT, as a
     * minimal EXIF segment holding only that tag — a portrait photo
     * is stored as landscape pixels + "rotate 90°", so dropping the
     * tag made it display sideways. GPS / camera / date are still
     * all removed; the output stays smaller than the original. */
    fun stripMetadata(input: File, output: File): Boolean {
        return try {
            // 2026-12-06 (audit I-M6): stream the segment/chunk
            // walk instead of readBytes() — the old version held
            // the whole file in memory TWICE (input bytes +
            // output copy), so a large photo reliably OOMed this
            // tool. The walk below copies segment by segment with
            // an 8 KB buffer and only ever holds one segment head
            // (≤ 64 KB) in memory. JPEG drops APP1 EXIF/XMP,
            // APP13, COM, JFXX/MP thumbnails and trailing data
            // after EOI; PNG drops text/time/eXIf plus unknown/
            // private chunks; WebP drops EXIF + XMP (clearing the
            // VP8X flags) — and the orientation tag alone is still
            // kept as a minimal segment, exactly as before. A
            // malformed file falls back to the re-encode below.
            val head = ByteArray(16)
            java.io.BufferedInputStream(java.io.FileInputStream(input), 8192).use { inp ->
                var read = 0
                while (read < 16) {
                    val r = inp.read(head, read, 16 - read)
                    if (r < 0) break
                    read += r
                }
            }
            val streamedOk = when {
                isJpegBytes(head) || isPngBytes(head) -> {
                    var ok = false
                    java.io.BufferedInputStream(java.io.FileInputStream(input), 8192).use { inp ->
                        FileOutputStream(output).use { out ->
                            ok = if (isJpegBytes(head)) stripJpegStream(inp, out)
                            else stripPngStream(inp, out)
                        }
                    }
                    ok
                }
                isWebPBytes(head) -> {
                    // Two passes over the file (see stripWebPFile):
                    // the VP8X chunk comes before EXIF, so the
                    // flag decision needs a pre-scan.
                    stripWebPFile(input, output)
                }
                else -> false
            }
            if (streamedOk && validOutput(output)) return true
            try { output.delete() } catch (_: Throwable) { }
            stripMetadataReencode(input, output)
        } catch (_: Throwable) {
            false
        }
    }

    /** Read exactly [buf.size] bytes, or false on EOF / error. */
    private fun readFully(inp: java.io.InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val r = try { inp.read(buf, read, buf.size - read) } catch (_: Throwable) { -1 }
            if (r < 0) return false
            read += r
        }
        return true
    }

    /** Read up to [buf.size] bytes; returns the count read
     *  (0 = clean EOF). Used where EOF at a chunk boundary is a
     *  normal end of file (WebP), not an error. */
    private fun readUpTo(inp: java.io.InputStream, buf: ByteArray): Int {
        var read = 0
        while (read < buf.size) {
            val r = try { inp.read(buf, read, buf.size - read) } catch (_: Throwable) { -1 }
            if (r < 0) break
            read += r
        }
        return read
    }

    /** Copy exactly [n] bytes from [inp] to [out] (8 KB buffer),
     *  or false on EOF / error. */
    private fun copyN(inp: java.io.InputStream, out: OutputStream, n: Long): Boolean {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val want = minOf(left, buf.size.toLong()).toInt()
            val r = try { inp.read(buf, 0, want) } catch (_: Throwable) { -1 }
            if (r < 0) return false
            try { out.write(buf, 0, r) } catch (_: Throwable) { return false }
            left -= r
        }
        return true
    }

    /** Skip exactly [n] bytes, or false on EOF / error. */
    private fun skipN(inp: java.io.InputStream, n: Long): Boolean {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val skipped = try { inp.skip(left) } catch (_: Throwable) { 0L }
            if (skipped > 0) {
                left -= skipped
                continue
            }
            // skip() may return 0 — read + drop instead.
            val want = minOf(left, buf.size.toLong()).toInt()
            val r = try { inp.read(buf, 0, want) } catch (_: Throwable) { -1 }
            if (r < 0) return false
            left -= r
        }
        return true
    }

    /** Re-encode without EXIF (fallback for TIFF/BMP/AVIF) — kept
     *  only when the result is NOT bigger than the original, so
     *  the compression law is never broken. */
    private fun stripMetadataReencode(input: File, output: File): Boolean {
        return try {
            val bitmap = FileUtils.decodeBitmapWithExif(input.absolutePath) ?: return false
            val isPng = formatOf(input) == Format.PNG
            val format = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            for (quality in listOf(90, 75)) {
                val tmp = File(
                    output.parent,
                    "femilaa_clean_tmp_${System.currentTimeMillis()}.jpg"
                )
                FileOutputStream(tmp).use { out ->
                    bitmap.compress(format, if (isPng) 100 else quality, out)
                }
                if (tmp.exists() && tmp.length() in 1..input.length()) {
                    val tmpSize = tmp.length()
                    tmp.copyTo(output, overwrite = true)
                    try { tmp.delete() } catch (_: Throwable) { }
                    bitmap.recycle()
                    return output.length() == tmpSize &&
                        validOutput(output)
                }
                try { tmp.delete() } catch (_: Throwable) { }
            }
            bitmap.recycle()
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun isJpegBytes(b: ByteArray) =
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    private fun isPngBytes(b: ByteArray) =
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()

    private fun isWebPBytes(b: ByteArray) =
        b.size >= 12 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()

    // ---- EXIF orientation helpers (v0.1.260, audit H11) ----
    // "Remove Metadata" used to drop the whole EXIF segment, which
    // also deleted the orientation tag — a portrait photo (stored as
    // landscape pixels + "rotate 90°") then displayed sideways.
    // Now the orientation tag alone is kept, rebuilt as a minimal
    // EXIF segment (26 bytes of TIFF, no GPS / camera / date). The
    // photo still displays upright, no private data remains, and the
    // output stays smaller than the original (lossless, no re-encode).

    private fun readU16(bytes: ByteArray, pos: Int, le: Boolean): Int {
        val b0 = bytes[pos].toInt() and 0xFF
        val b1 = bytes[pos + 1].toInt() and 0xFF
        return if (le) b0 or (b1 shl 8) else (b0 shl 8) or b1
    }

    private fun readU32(bytes: ByteArray, pos: Int, le: Boolean): Long {
        val b0 = bytes[pos].toLong() and 0xFF
        val b1 = bytes[pos + 1].toLong() and 0xFF
        val b2 = bytes[pos + 2].toLong() and 0xFF
        val b3 = bytes[pos + 3].toLong() and 0xFF
        return if (le) b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    /** Orientation (1–8) from a TIFF header at [start] ([len] bytes),
     *  or null when absent / malformed. Skips an "Exif\0\0" prefix
     *  when present (some WebP EXIF chunks carry one). */
    private fun tiffOrientationAt(bytes: ByteArray, start: Int, len: Int): Int? {
        return try {
            if (start < 0 || len < 0 || start + len > bytes.size) return null
            var s = start
            var l = len
            if (l >= 6 && bytes[s] == 'E'.code.toByte() && bytes[s + 1] == 'x'.code.toByte() &&
                bytes[s + 2] == 'i'.code.toByte() && bytes[s + 3] == 'f'.code.toByte() &&
                bytes[s + 4] == 0.toByte() && bytes[s + 5] == 0.toByte()
            ) {
                s += 6
                l -= 6
            }
            if (l < 8) return null
            val le = when {
                bytes[s] == 0x49.toByte() && bytes[s + 1] == 0x49.toByte() -> true
                bytes[s] == 0x4D.toByte() && bytes[s + 1] == 0x4D.toByte() -> false
                else -> return null
            }
            if (readU16(bytes, s + 2, le) != 42) return null
            val ifd0 = readU32(bytes, s + 4, le).toInt()
            if (ifd0 < 0 || ifd0 + 2 > l) return null
            val count = readU16(bytes, s + ifd0, le)
            for (i in 0 until count) {
                val e = s + ifd0 + 2 + i * 12
                if (e + 12 > s + l) return null
                if (readU16(bytes, e, le) == 0x0112) {
                    if (readU16(bytes, e + 2, le) == 3 && readU32(bytes, e + 4, le) == 1L) {
                        return readU16(bytes, e + 8, le)
                    }
                    return null
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    /** Minimal TIFF (26 bytes, little-endian) holding ONLY the
     *  orientation tag — everything else (GPS, camera, date) is gone. */
    private fun minimalTiffOrientation(orientation: Int): ByteArray {
        val out = ByteArrayOutputStream(26)
        out.write('I'.code); out.write('I'.code)
        out.write(42); out.write(0)
        out.write(8); out.write(0); out.write(0); out.write(0)
        out.write(1); out.write(0)
        out.write(0x12); out.write(0x01)
        out.write(3); out.write(0)
        out.write(1); out.write(0); out.write(0); out.write(0)
        out.write(orientation and 0xFF); out.write((orientation shr 8) and 0xFF)
        out.write(0); out.write(0)
        out.write(0); out.write(0); out.write(0); out.write(0)
        return out.toByteArray()
    }

    /** Minimal JPEG APP1 segment ("Exif\0\0" + minimal TIFF). */
    private fun minimalExifJpegSegment(orientation: Int): ByteArray {
        val payload = ByteArrayOutputStream()
        payload.write("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
        payload.write(minimalTiffOrientation(orientation))
        val data = payload.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xE1)
        val len = data.size + 2
        out.write((len shr 8) and 0xFF); out.write(len and 0xFF)
        out.write(data)
        return out.toByteArray()
    }

    /** Minimal PNG eXIf chunk (length + type + minimal TIFF + CRC). */
    private fun minimalExifPngChunk(orientation: Int): ByteArray {
        val data = minimalTiffOrientation(orientation)
        val type = "eXIf".toByteArray(Charsets.US_ASCII)
        val crc = CRC32()
        crc.update(type)
        crc.update(data)
        val crcValue = crc.value
        val out = ByteArrayOutputStream()
        out.write((data.size shr 24) and 0xFF); out.write((data.size shr 16) and 0xFF)
        out.write((data.size shr 8) and 0xFF); out.write(data.size and 0xFF)
        out.write(type)
        out.write(data)
        out.write(((crcValue shr 24) and 0xFF).toInt())
        out.write(((crcValue shr 16) and 0xFF).toInt())
        out.write(((crcValue shr 8) and 0xFF).toInt())
        out.write((crcValue and 0xFF).toInt())
        return out.toByteArray()
    }

    /** JPEG: copy every segment verbatim except the metadata
     *  segments — APP1 EXIF/XMP (orientation tag alone kept, see
     *  above), APP13 (Photoshop IRB / IPTC / embedded thumbnail),
     *  COM comments, the APP0 JFXX thumbnail extension, APP2 MP
     *  Extension (multi-picture thumbnails; an ICC_PROFILE colour
     *  profile is kept), and any trailing data after EOI. JFIF
     *  APP0, quantization / Huffman / SOF / SOS headers and the
     *  scan data are copied byte-identical. Returns false when
     *  the file is malformed (caller falls back). Streaming: only
     *  one segment head (≤ 64 KB — the JPEG length field caps a
     *  segment at 65533 bytes) is ever in memory; scan data is
     *  copied in 8 KB blocks by [copyJpegScan]. */
    private fun stripJpegStream(rawInp: java.io.InputStream, out: OutputStream): Boolean {
        // Pushback: the scan copier can meet the next segment's
        // marker (progressive JPEGs have several SOS scans) and
        // must hand those bytes back to this loop. 16 KB covers a
        // full 8 KB scan chunk tail plus the 2 marker bytes.
        val inp = java.io.PushbackInputStream(rawInp, 16384)
        val soi = ByteArray(2)
        if (!readFully(inp, soi)) return false
        if (soi[0] != 0xFF.toByte() || soi[1] != 0xD8.toByte()) return false
        out.write(soi)
        var wroteOrientation = false
        while (true) {
            // Marker: 0xFF, any fill 0xFF bytes, then the code.
            // 0x00 is byte-stuffing, legal only inside scan data.
            if (inp.read() != 0xFF) return false
            var marker = inp.read()
            while (marker == 0xFF) marker = inp.read()
            if (marker < 0 || marker == 0x00) return false
            if (marker == 0xD9) { // EOI — trailing data is dropped.
                out.write(0xFF)
                out.write(0xD9)
                return true
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                // Standalone markers have no length field.
                out.write(0xFF)
                out.write(marker)
                continue
            }
            val lenBytes = ByteArray(2)
            if (!readFully(inp, lenBytes)) return false
            val len = ((lenBytes[0].toInt() and 0xFF) shl 8) or
                (lenBytes[1].toInt() and 0xFF)
            if (len < 2) return false
            val dataLen = len - 2
            when (marker) {
                0xDA -> { // SOS header, then entropy-coded scan data.
                    out.write(0xFF)
                    out.write(marker)
                    out.write(lenBytes)
                    if (!copyN(inp, out, dataLen.toLong())) return false
                    if (copyJpegScan(inp, out) != ScanEnd.NEXT_SEGMENT) return true
                    // NEXT_SEGMENT: another segment follows the scan
                    // (progressive JPEG) — loop round and parse it.
                }
                0xED, 0xFE -> { // APP13 / COM: drop the whole segment.
                    if (!skipN(inp, dataLen.toLong())) return false
                }
                0xE0, 0xE1, 0xE2 -> {
                    // APP0 / APP1 / APP2 fit in memory (≤ 65533 bytes
                    // by the length field) and need a content check:
                    // JFXX thumbnail / EXIF / XMP / MP Extension are
                    // metadata, JFIF / ICC_PROFILE / other APP1 are
                    // kept exactly as before.
                    val seg = ByteArray(dataLen)
                    if (!readFully(inp, seg)) return false
                    val isThumbnail = when (marker) {
                        0xE0 -> startsWithAscii(seg, 0, "JFXX\u0000")
                        0xE2 -> startsWithAscii(seg, 0, "MP Extension\u0000") ||
                            startsWithAscii(seg, 0, "MPF\u0000")
                        else -> false
                    }
                    val isExif = marker == 0xE1 &&
                        startsWithAscii(seg, 0, "Exif\u0000\u0000")
                    val isXmp = marker == 0xE1 && (
                        startsWithAscii(seg, 0, "http://ns.adobe.com/xap/1.0/") ||
                            startsWithAscii(seg, 0, "http://ns.adobe.com/xmp/extension/")
                        )
                    if (isExif) {
                        // Keep ONLY the orientation tag (minimal
                        // segment) so a rotated photo still displays
                        // upright; upright/absent drops it entirely.
                        val orientation = tiffOrientationAt(seg, 6, dataLen - 6)
                        if (orientation != null && orientation != 1 && !wroteOrientation) {
                            out.write(minimalExifJpegSegment(orientation))
                            wroteOrientation = true
                        }
                    } else if (!isThumbnail && !isXmp) {
                        out.write(0xFF)
                        out.write(marker)
                        out.write(lenBytes)
                        out.write(seg)
                    }
                    // (Thumbnail / XMP segments are dropped.)
                }
                else -> {
                    out.write(0xFF)
                    out.write(marker)
                    out.write(lenBytes)
                    if (!copyN(inp, out, dataLen.toLong())) return false
                }
            }
        }
    }

    private enum class ScanEnd { EOI, EOF, NEXT_SEGMENT }

    /** Copy entropy-coded scan data until EOI, EOF, or the next
     *  segment marker. Inside scan data 0xFF is always stuffed
     *  (FF 00), a restart marker (FF D0–D7), fill (FF FF…), EOI
     *  (FF D9), or the start of the next segment — anything else
     *  after 0xFF ends the scan, and those two bytes (plus the
     *  unread chunk tail) are pushed back for the segment loop.
     *  Trailing data after EOI is never read, so it is dropped.
     *  A truncated scan (EOF, no EOI) copies everything there is,
     *  exactly as the old copy-rest behaviour did. */
    private fun copyJpegScan(
        inp: java.io.PushbackInputStream,
        out: OutputStream
    ): ScanEnd {
        val buf = ByteArray(8192)
        val emit = ByteArray(8192)
        var emitLen = 0
        fun flush() {
            if (emitLen > 0) {
                out.write(emit, 0, emitLen)
                emitLen = 0
            }
        }
        fun put(b: Int) {
            emit[emitLen++] = b.toByte()
            if (emitLen == emit.size) flush()
        }
        var pendingFF = false
        while (true) {
            val n = try { inp.read(buf) } catch (_: Throwable) { -1 }
            if (n < 0) {
                if (pendingFF) put(0xFF)
                flush()
                return ScanEnd.EOF
            }
            var i = 0
            while (i < n) {
                val b = buf[i].toInt() and 0xFF
                i++
                if (pendingFF) {
                    when {
                        b == 0xFF -> Unit // fill byte, dropped
                        b == 0x00 || b in 0xD0..0xD7 -> {
                            put(0xFF)
                            put(b)
                            pendingFF = false
                        }
                        b == 0xD9 -> {
                            put(0xFF)
                            put(0xD9)
                            flush()
                            return ScanEnd.EOI
                        }
                        else -> {
                            flush()
                            // Push back the marker and the unread
                            // chunk tail (tail first — pushback is
                            // a stack, so the marker reads first).
                            if (i < n) inp.unread(buf, i, n - i)
                            inp.unread(byteArrayOf(0xFF.toByte(), b.toByte()))
                            return ScanEnd.NEXT_SEGMENT
                        }
                    }
                } else if (b == 0xFF) {
                    pendingFF = true
                } else {
                    put(b)
                }
            }
        }
    }

    private fun startsWithAscii(bytes: ByteArray, pos: Int, prefix: String): Boolean {
        if (pos + prefix.length > bytes.size) return false
        for (i in prefix.indices) {
            if (bytes[pos + i] != prefix[i].code.toByte()) return false
        }
        return true
    }

    /** PNG chunks that carry pixels or rendering, kept verbatim:
     *  critical (IHDR / PLTE / tRNS / IDAT / IEND), colour
     *  (gAMA / cHRM / sRGB / iCCP — an ICC profile holds a profile
     *  name at most, no personal data, and dropping it shifts
     *  colours), background / resolution / significant bits /
     *  histogram / stereo, and APNG animation (acTL / fcTL /
     *  fdAT). Everything else — tEXt / zTXt / iTXt text, tIME,
     *  and every unknown or private chunk — is dropped. eXIf is
     *  handled separately (orientation tag alone kept). */
    private val PNG_KEEP_CHUNKS = setOf(
        "IHDR", "PLTE", "tRNS", "IDAT", "IEND",
        "gAMA", "cHRM", "sRGB", "iCCP",
        "bKGD", "pHYs", "sBIT", "hIST", "sTER",
        "acTL", "fcTL", "fdAT"
    )

    /** PNG: copy the keep-list chunks verbatim, drop the rest
     *  (see [PNG_KEEP_CHUNKS]). Returns false when malformed.
     *  Streaming: chunk data is copied in 8 KB blocks; only an
     *  eXIf head (≤ 64 KB, enough to find the orientation tag)
     *  is ever held in memory. Trailing data after IEND is
     *  never read, so it is dropped. */
    private fun stripPngStream(inp: java.io.InputStream, out: OutputStream): Boolean {
        val sig = ByteArray(8)
        if (!readFully(inp, sig)) return false
        val expected = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        if (!sig.contentEquals(expected)) return false
        out.write(sig)
        var wroteOrientation = false
        while (true) {
            val header = ByteArray(8)
            if (!readFully(inp, header)) return false
            val len = ((header[0].toLong() and 0xFF) shl 24) or
                ((header[1].toLong() and 0xFF) shl 16) or
                ((header[2].toLong() and 0xFF) shl 8) or
                (header[3].toLong() and 0xFF)
            // PNG lengths are signed 31-bit; a larger value (or a
            // non-letter chunk type) is malformed, never a chunk
            // to copy or skip blindly.
            if (len > 0x7FFFFFFFL) return false
            val typeBytes = header.copyOfRange(4, 8)
            if (typeBytes.any {
                    val c = it.toInt() and 0xFF
                    !(c in 0x41..0x5A || c in 0x61..0x7A)
                }
            ) return false
            val type = String(header, 4, 4, Charsets.US_ASCII)
            when {
                type == "eXIf" -> {
                    // Keep ONLY the orientation tag (minimal chunk)
                    // so a rotated photo still displays upright —
                    // drop the chunk entirely only when the photo
                    // is already upright (orientation 1 / absent).
                    // Read only a head for the parse; skip the rest
                    // of the chunk + CRC.
                    val headLen = minOf(len, 65536L).toInt()
                    val head = ByteArray(headLen)
                    if (!readFully(inp, head)) return false
                    if (!skipN(inp, len - headLen)) return false
                    val crc = ByteArray(4)
                    if (!readFully(inp, crc)) return false
                    val orientation = tiffOrientationAt(head, 0, headLen)
                    if (orientation != null && orientation != 1 && !wroteOrientation) {
                        out.write(minimalExifPngChunk(orientation))
                        wroteOrientation = true
                    }
                }
                type in PNG_KEEP_CHUNKS -> {
                    out.write(header)
                    if (!copyN(inp, out, len)) return false
                    val crc = ByteArray(4)
                    if (!readFully(inp, crc)) return false
                    out.write(crc)
                }
                else -> {
                    // Text / time / unknown / private chunk: drop
                    // data + CRC.
                    if (!skipN(inp, len)) return false
                    val crc = ByteArray(4)
                    if (!readFully(inp, crc)) return false
                }
            }
            if (type == "IEND") return true
        }
    }

    /** WebP chunks that carry the image itself. One of these
     *  claiming to extend past the RIFF size means the file is
     *  malformed (caller falls back) — a non-essential chunk
     *  doing so is trailing junk and is dropped with the rest. */
    private val WEBP_ESSENTIAL_CHUNKS = setOf(
        "VP8X", "VP8 ", "VP8L", "ANIM", "ANMF", "ALPH", "ICCP"
    )

    /** Pre-scan a WebP file (chunk headers only, inside the RIFF
     *  bounds): does an EXIF chunk exist, what orientation does
     *  it hold, and does an XMP chunk exist? Returns
     *  (exifExists, orientation-or-null, xmpExists). The main
     *  pass needs the answers before it reaches VP8X, which
     *  comes first, so its flag bits can be cleared exactly. */
    private fun webpMetadataPreScan(input: File): Triple<Boolean, Int?, Boolean> {
        return try {
            var exifExists = false
            var orientation: Int? = null
            var xmpExists = false
            java.io.BufferedInputStream(java.io.FileInputStream(input), 8192).use { inp ->
                val riff = ByteArray(12)
                if (!readFully(inp, riff)) return Triple(false, null, false)
                val riffSize = (riff[4].toLong() and 0xFF) or
                    ((riff[5].toLong() and 0xFF) shl 8) or
                    ((riff[6].toLong() and 0xFF) shl 16) or
                    ((riff[7].toLong() and 0xFF) shl 24)
                var remaining = riffSize - 4
                while (remaining >= 8) {
                    val header = ByteArray(8)
                    if (readUpTo(inp, header) < 8) break
                    val type = String(header, 0, 4, Charsets.US_ASCII)
                    val size = (header[4].toLong() and 0xFF) or
                        ((header[5].toLong() and 0xFF) shl 8) or
                        ((header[6].toLong() and 0xFF) shl 16) or
                        ((header[7].toLong() and 0xFF) shl 24)
                    if (8 + size + (size % 2) > remaining) break
                    when (type) {
                        "EXIF" -> {
                            exifExists = true
                            val headLen = minOf(size, 65536L).toInt()
                            val head = ByteArray(headLen)
                            if (!readFully(inp, head)) break
                            orientation = tiffOrientationAt(head, 0, headLen)
                            if (!skipN(inp, size - headLen + (size % 2))) break
                        }
                        "XMP " -> {
                            xmpExists = true
                            if (!skipN(inp, size + (size % 2))) break
                        }
                        else -> if (!skipN(inp, size + (size % 2))) break
                    }
                    remaining -= 8 + size + (size % 2)
                }
            }
            Triple(exifExists, orientation, xmpExists)
        } catch (_: Throwable) {
            Triple(false, null, false)
        }
    }

    /** WebP: copy every RIFF chunk verbatim except EXIF and XMP,
     *  and clear the VP8X EXIF / XMP flag bits when those chunks
     *  are really gone, so the file stays consistent. The walk
     *  is bounded by the RIFF size, so trailing data after the
     *  RIFF container is dropped. Returns false when malformed
     *  (caller falls back). Streaming: chunk data is copied in
     *  8 KB blocks; only an EXIF head (≤ 64 KB) is ever held in
     *  memory. The RIFF size field is patched at the end when
     *  the output length differs from the declared size. */
    private fun stripWebPFile(input: File, output: File): Boolean {
        // Keep ONLY the orientation tag when the photo is rotated
        // — the VP8X EXIF flag then stays set, since an EXIF chunk
        // still exists (just minimal). XMP is always dropped.
        val (exifExists, orientation, xmpExists) = webpMetadataPreScan(input)
        val keepOrientation = orientation?.takeIf { it != 1 }
        return try {
            var written = 0L
            var declaredRiffSize = -1L
            FileOutputStream(output).use { out ->
                java.io.BufferedInputStream(java.io.FileInputStream(input), 8192).use { inp ->
                    val riff = ByteArray(12)
                    if (!readFully(inp, riff)) return false
                    if (!isWebPBytes(riff)) return false
                    declaredRiffSize = (riff[4].toLong() and 0xFF) or
                        ((riff[5].toLong() and 0xFF) shl 8) or
                        ((riff[6].toLong() and 0xFF) shl 16) or
                        ((riff[7].toLong() and 0xFF) shl 24)
                    if (declaredRiffSize < 4) return false
                    out.write(riff)
                    written = 12L
                    var remaining = declaredRiffSize - 4
                    var wroteOrientation = false
                    while (remaining > 0) {
                        if (remaining < 8) return false // truncated header
                        val header = ByteArray(8)
                        val got = readUpTo(inp, header)
                        if (got == 0) break // EOF, RIFF size overstated
                        if (got < 8) return false // truncated header
                        val type = String(header, 0, 4, Charsets.US_ASCII)
                        val size = (header[4].toLong() and 0xFF) or
                            ((header[5].toLong() and 0xFF) shl 8) or
                            ((header[6].toLong() and 0xFF) shl 16) or
                            ((header[7].toLong() and 0xFF) shl 24)
                        val pad = (size % 2).toInt()
                        if (8 + size + pad > remaining) {
                            // Essential chunk past the RIFF end =
                            // malformed; anything else is trailing
                            // junk — drop it and everything after.
                            if (type in WEBP_ESSENTIAL_CHUNKS) return false
                            break
                        }
                        remaining -= 8 + size + pad
                        when (type) {
                            "EXIF" -> {
                                val headLen = minOf(size, 65536L).toInt()
                                val head = ByteArray(headLen)
                                if (!readFully(inp, head)) return false
                                if (!skipN(inp, size - headLen + pad)) return false
                                if (keepOrientation != null && !wroteOrientation) {
                                    // Minimal EXIF chunk (26-byte
                                    // TIFF, even — no pad).
                                    val data = minimalTiffOrientation(keepOrientation)
                                    out.write("EXIF".toByteArray(Charsets.US_ASCII))
                                    out.write(data.size and 0xFF)
                                    out.write((data.size shr 8) and 0xFF)
                                    out.write((data.size shr 16) and 0xFF)
                                    out.write((data.size shr 24) and 0xFF)
                                    out.write(data)
                                    written += 8 + data.size
                                    wroteOrientation = true
                                }
                                // (A duplicate EXIF chunk after one
                                // was kept is dropped.)
                            }
                            "XMP " -> {
                                if (!skipN(inp, size + pad)) return false
                            }
                            "VP8X" -> {
                                if (size < 10) return false
                                // The VP8X flags byte (first data
                                // byte) says whether EXIF / XMP
                                // chunks exist — clear a bit only
                                // when that chunk existed and is
                                // really gone. No such chunk at all
                                // means the copy stays byte-identical
                                // here, so the flag is left alone.
                                val first = ByteArray(10)
                                if (!readFully(inp, first)) return false
                                out.write(header)
                                var flags = first[0].toInt() and 0xFF
                                if (exifExists && keepOrientation == null) {
                                    flags = flags and 0xF7
                                }
                                if (xmpExists) {
                                    flags = flags and 0xFB
                                }
                                out.write(flags)
                                out.write(first, 1, 9)
                                written += 8 + 10
                                if (!copyN(inp, out, size - 10 + pad)) return false
                                written += size - 10 + pad
                            }
                            else -> {
                                out.write(header)
                                written += 8
                                if (!copyN(inp, out, size + pad)) return false
                                written += size + pad
                            }
                        }
                    }
                }
            }
            if (written - 8 != declaredRiffSize) {
                // Fix the RIFF size field (file size - 8,
                // little-endian) now the final length is known.
                val riffSize = (written - 8).toInt()
                java.io.RandomAccessFile(output, "rw").use { raf ->
                    raf.seek(4)
                    raf.write(riffSize and 0xFF)
                    raf.write((riffSize shr 8) and 0xFF)
                    raf.write((riffSize shr 16) and 0xFF)
                    raf.write((riffSize shr 24) and 0xFF)
                }
            }
            validOutput(output)
        } catch (_: Throwable) {
            false
        }
    }
}
