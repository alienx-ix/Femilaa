package com.hakunaa.app.pdf

import kotlin.math.ln

/**
 * Pure maths for Custom-size PDF compression (v0.1.354).
 *
 * The user asked for ONE visible run (page counter 1..N once)
 * landing slightly BELOW the target (10 MB -> about 9.8 MB,
 * never exact, never above, not far below). The old code
 * re-encoded the whole PDF up to 4 times, so the page counter
 * restarted again and again. Now the parameters are chosen
 * up front (pre-analysis + a small sample calibration) and
 * then fine-tuned image by image inside the single pass:
 * every encoded image tells us its real size, and the level
 * for the REMAINING images is adjusted so the total lands on
 * the aim. No second pass, no restarted counter.
 *
 * This file is deliberately free of Android/PDFBox types so
 * the maths can be unit-tested on a plain JVM.
 */
object CustomTargetMath {

    /** Aim slightly below the target: 98% of the target bytes
     *  (10 MB -> 9.8 MB). Exact-target files can read as over
     *  the limit on other systems, so exact is a bug here. */
    fun aimBytes(targetBytes: Long): Long {
        if (targetBytes <= 0L) return 0L
        return (targetBytes * 98L) / 100L
    }

    /**
     * Compression ladder for Custom ONLY, best quality first.
     * Index 2..15 are the established Smart/Custom levels
     * (200 DPI/JPEG 90% down to the 24 DPI/JPEG 6% floor);
     * indices 0..1 (300/95, 250/92) exist so a target close
     * to the original size can land close to the target
     * instead of far below it. The floor is unchanged: below
     * it the honest answer is "Smallest possible".
     */
    val ladder: List<Pair<Int, Float>> = listOf(
        300 to 0.95f, 250 to 0.92f,
        200 to 0.90f, 150 to 0.82f, 100 to 0.70f, 72 to 0.60f,
        72 to 0.50f, 72 to 0.40f, 72 to 0.30f, 72 to 0.20f,
        60 to 0.18f, 50 to 0.15f, 42 to 0.12f, 36 to 0.10f,
        30 to 0.08f, 24 to 0.06f
    )

    /** Continuous level -> (dpi, quality), interpolated
     *  between ladder steps so the size can be tuned finely
     *  instead of jumping a whole step (about 22% a step). */
    fun paramsAt(level: Double): Pair<Int, Float> {
        val clamped = level.coerceIn(0.0, ladder.lastIndex.toDouble())
        val i = clamped.toInt().coerceAtMost(ladder.lastIndex - 1)
        val frac = (clamped - i).toFloat()
        val (dpiA, qA) = ladder[i]
        val (dpiB, qB) = ladder[i + 1]
        val dpi = (dpiA + (dpiB - dpiA) * frac).toInt().coerceAtLeast(12)
        val quality = (qA + (qB - qA) * frac).coerceIn(0.04f, 0.97f)
        return dpi to quality
    }

    /** Ladder index of an exact Smart level (dpi, quality),
     *  or -1 when it is not a ladder step. */
    fun ladderIndex(dpi: Int, quality: Float): Int =
        ladder.indexOfFirst { it.first == dpi && it.second == quality }

    /** One ladder step multiplies the encoded size by about
     *  this much (measured behaviour of the Smart ladder). */
    const val STEP_RATIO = 0.78

    /**
     * Level whose predicted size ratio is [neededRatio],
     * given that [observedRatio] was measured at
     * [observedLevel]. This is the feedback step: after each
     * image, the remaining budget gives a needed ratio for
     * the remaining images, and this turns it into the next
     * level. The move is clamped so one unusual page cannot
     * swing the quality wildly.
     */
    fun levelForRatio(
        neededRatio: Double,
        observedRatio: Double,
        observedLevel: Double,
        maxMove: Double = 1.5
    ): Double {
        if (neededRatio <= 0.0) return ladder.lastIndex.toDouble()
        if (observedRatio <= 0.0) return observedLevel
        val delta = ln(neededRatio / observedRatio) / ln(STEP_RATIO)
        val clampedDelta = delta.coerceIn(-maxMove, maxMove)
        return (observedLevel + clampedDelta)
            .coerceIn(0.0, ladder.lastIndex.toDouble())
    }

    /**
     * Starting level from the target/original ratio alone
     * (no Smart sizes, before sample calibration). Same
     * thresholds the Custom estimate has always used, shifted
     * by the two gentler steps at the top of the ladder.
     */
    fun initialLevel(targetBytes: Long, inputSize: Long): Double {
        val ratio = if (inputSize > 0) {
            targetBytes.toDouble() / inputSize.toDouble()
        } else 1.0
        return when {
            ratio >= 0.85 -> 0.0
            ratio >= 0.75 -> 1.0
            ratio >= 0.65 -> 2.0
            ratio >= 0.45 -> 3.0
            ratio >= 0.30 -> 4.0
            ratio >= 0.20 -> 5.0
            ratio >= 0.15 -> 6.0
            ratio >= 0.11 -> 7.0
            ratio >= 0.08 -> 8.0
            ratio >= 0.055 -> 9.0
            ratio >= 0.04 -> 10.0
            ratio >= 0.03 -> 11.0
            ratio >= 0.022 -> 12.0
            ratio >= 0.016 -> 13.0
            ratio >= 0.012 -> 14.0
            else -> 15.0
        }
    }

    /**
     * Starting level from already-computed Smart level sizes
     * for this same input: log-interpolate the level whose
     * real size equals [aim]. [known] is (dpi, quality, size)
     * best quality first. Null when nothing usable is known.
     */
    fun levelFromKnownSizes(
        known: List<Triple<Int, Float, Long>>,
        aim: Long
    ): Double? {
        val points = known.mapNotNull { (dpi, q, size) ->
            val idx = ladderIndex(dpi, q)
            if (idx >= 0 && size > 0L) idx.toDouble() to size.toDouble()
            else null
        }.sortedBy { it.first }
        if (points.isEmpty() || aim <= 0L) return null
        val aimD = aim.toDouble()
        // Exact bracket: interpolate between neighbours.
        for (i in 0 until points.size - 1) {
            val (levelA, sizeA) = points[i]
            val (levelB, sizeB) = points[i + 1]
            if (sizeA >= aimD && aimD >= sizeB && sizeA > sizeB) {
                val frac = ln(sizeA / aimD) / ln(sizeA / sizeB)
                return (levelA + (levelB - levelA) * frac)
                    .coerceIn(0.0, ladder.lastIndex.toDouble())
            }
        }
        // Outside the known range: extrapolate by step ratio
        // from the nearest known point.
        val nearest = if (aimD > points.first().second) {
            points.first()
        } else {
            points.last()
        }
        val delta = ln(aimD / nearest.second) / ln(STEP_RATIO)
        return (nearest.first + delta)
            .coerceIn(0.0, ladder.lastIndex.toDouble())
    }

    /**
     * Saved name for a Custom result:
     * "femilaa_unlocked_merged.pdf" + 10 MB ->
     * "femilaa_unlocked_merged_target_10mb.pdf".
     * The original base name stays first (never starts with
     * "target"), the target is the value+unit as entered,
     * lowercase, no space. Path-hostile characters in the
     * original name become "_"; a blank base becomes
     * "document".
     */
    fun customTargetFileName(
        originalName: String,
        value: Int,
        unitMb: Boolean
    ): String {
        val rawBase = originalName.substringBeforeLast(".", originalName)
        val cleaned = rawBase.map { ch ->
            if (ch in "/\\:*?\"<>|" || ch.code < 32) '_' else ch
        }.joinToString("").trim().trim('.').trim()
        val base = cleaned.ifBlank { "document" }
        val unit = if (unitMb) "mb" else "kb"
        return "${base}_target_${value}${unit}.pdf"
    }
}
