package com.hakunaa.app.video

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Statistics
import com.hakunaa.app.core.Presets

/**
 * Video tools — FFmpegKit (native FFmpeg), same engine as the
 * analysed reference app (Video Converter v1.2.15, FFmpegKit GPL
 * with libx264/libx265). Three operations:
 * - Compress: re-encode at a chosen CRF/codec/resolution (MP4 out).
 * - Convert: re-encode into another container (MP4/WebM/MOV/MKV).
 * - MP3: extract the audio track as an MP3 file.
 *
 * Compress keeps ORIGINAL resolution by default — no -vf scale
 * filter is added unless the user picks 720p/1080p. That is the
 * whole quality rule: other apps blur because they drop to 720p /
 * 800 kbps. Resolution is the user's choice, not a hidden default.
 *
 * Default compress: libx264, CRF 28, preset fast, AAC 128k.
 * H.265 (libx265) is offered as an option: ~50% smaller than H.264
 * at the same quality, but slower and older phones may not play it.
 */
object VideoCompressor {

    /** v0.1.350: bumped by [cancel]; every public entry point
     *  captures the current value as its run token. Closes the
     *  between-rungs race: a Cancel tapped after one ladder
     *  attempt finished but before the next session existed
     *  used to cancel a dead session id and the next attempt
     *  ran anyway. A token (not a boolean) means starting a NEW
     *  run can never revive a cancelled old ladder. */
    /** v0.1.356: cancel owners. A Single-tool cancel/timeout
     *  must not kill a Multi encode (and vice versa); WhatsApp
     *  owns its own session entirely. cancel() with no owner
     *  (Activity destroy / leaving Video Tools) stops both. */
    const val OWNER_SINGLE = "single"
    const val OWNER_MULTI = "multi"

    private val cancelGenerations = mutableMapOf<String, Int>()
    private val liveSessions = mutableMapOf<Long, String>()

    private fun generationOf(owner: String): Int =
        synchronized(cancelGenerations) { cancelGenerations[owner] ?: 0 }

    private fun isCancelled(owner: String, token: Int): Boolean =
        generationOf(owner) != token

    // ---- Shared FFmpeg progress dispatcher (v0.1.356) ----
    // FFmpegKit has ONE global statistics callback per process.
    // Every encode path used to install its own, so the last
    // starter stole progress from (and received progress for)
    // every other running encode — WhatsApp vs Multi cross-talk.
    // One dispatcher now routes each Statistics by sessionId to
    // exactly the run that owns it. Reinstalled on every run
    // start (another path may have replaced it).
    private val progressHandlers = mutableMapOf<Long, (Statistics) -> Unit>()

    fun registerProgress(sessionId: Long, handler: (Statistics) -> Unit) {
        synchronized(progressHandlers) { progressHandlers[sessionId] = handler }
        FFmpegKitConfig.enableStatisticsCallback { statistics: Statistics ->
            val h = synchronized(progressHandlers) {
                progressHandlers[statistics.sessionId]
            } ?: return@enableStatisticsCallback
            try { h(statistics) } catch (_: Throwable) { }
        }
    }

    fun unregisterProgress(sessionId: Long) {
        synchronized(progressHandlers) { progressHandlers.remove(sessionId) }
    }
    enum class Codec(val ffmpegName: String, val fileSuffix: String) {
        H264("libx264", "h264"),
        H265("libx265", "h265"),
        // AV1 (libaom-av1): 20–30% smaller than H.265 at the same quality,
        // but very slow on phones. Offered as an option, never the default.
        // AV1 CRF runs 0–63; the same preset CRF values are reused here.
        AV1("libaom-av1", "av1")
    }

    /** Output resolution. ORIGINAL keeps the source size (no scale filter).
     *  v0.1.356 (H5): the cap is on the SHORT side — 720p
     *  portrait is 720x1280, not 405x720. The old
     *  scale=-2:720 capped height only, so portrait videos
     *  came out far smaller than the chosen quality.
     *  Landscape output is byte-identical to before. */
    enum class Resolution(val scaleFilter: String?, val label: String) {
        ORIGINAL(null, "Original"),
        P720("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(720\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(720\\,ih)/2)*2\\,-2)'", "720p"),
        P1080("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(1080\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(1080\\,ih)/2)*2\\,-2)'", "1080p"),
        P480("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(480\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(480\\,ih)/2)*2\\,-2)'", "480p"),
        // v0.1.204 Advanced redesign (user 2026-11-30): more
        // resolutions — data entries ONLY, no encode logic change.
        P960("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(960\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(960\\,ih)/2)*2\\,-2)'", "960p"),
        P640("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(640\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(640\\,ih)/2)*2\\,-2)'", "640p"),
        P360("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(360\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(360\\,ih)/2)*2\\,-2)'", "360p"),
        P320("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(320\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(320\\,ih)/2)*2\\,-2)'", "320p"),
        P240("scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min(240\\,iw)/2)*2)':h='if(gt(iw\\,ih)\\,trunc(min(240\\,ih)/2)*2\\,-2)'", "240p")
    }

    /** Output container for Convert. WebM uses VP9 + Opus (best for web). */
    enum class OutputFormat(
        val extension: String,
        val videoCodec: String,
        val audioCodec: String,
        val mime: String,
        val label: String
    ) {
        MP4("mp4", "libx264", "aac", "video/mp4", "MP4"),
        WEBM("webm", "libvpx-vp9", "libopus", "video/webm", "WebM"),
        MOV("mov", "libx264", "aac", "video/quicktime", "MOV"),
        MKV("mkv", "libx264", "aac", "video/x-matroska", "MKV")
    }

    /** Rotate / flip a video. The filter is applied to the video
     *  stream; the audio stream is copied untouched. */
    enum class RotateMode(val filter: String, val label: String) {
        CW90("transpose=1", "90° Clockwise"),
        CCW90("transpose=2", "90° Counter-clockwise"),
        ROT180("transpose=1,transpose=1", "180°"),
        FLIP_H("hflip", "Flip Horizontal"),
        FLIP_V("vflip", "Flip Vertical")
    }

    /**
     * Build the Rotate command: re-encode with libx264 at CRF 28
     * (same quality as Compress), apply the rotate/flip filter,
     * copy the audio stream as-is.
     */
    fun buildRotateCommand(
        inputPath: String,
        outputPath: String,
        mode: RotateMode,
        crf: Int = 28,
        hasAudio: Boolean = true
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"; args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters from the output. Rotation is safe: FFmpeg
        // autorotates on decode, so re-encodes bake it into the
        // pixels (verified: 320x240 + rotate -> 240x320, no
        // rotation tag left to lose).
        args += "-map_metadata"; args += "-1"
        args += "-map_chapters"; args += "-1"
        args += "-c:v"; args += "libx264"
        args += "-crf"; args += crf.toString()
        args += "-pix_fmt"; args += "yuv420p"
        args += "-vf"; args += mode.filter
        if (hasAudio) {
            args += "-c:a"; args += "aac"
            args += "-b:a"; args += Presets.AUDIO_BITRATE
        }
        args += outputPath
        return args.toTypedArray()
    }

    /**
     * Free-angle rotate (v0.1.199): rotate by ANY angle with the
     * FFmpeg `rotate` filter (angle in radians, black fill). The
     * output size is the bounding box of the rotated frame, so a
     * 90-degree turn swaps width/height and a 45-degree turn keeps
     * the whole frame (no cropping). ADDITIVE — the fixed
     * transpose/flip RotateMode path above is untouched.
     *
     * Zoom/pan (from the Rotate preview) are honoured HONESTLY:
     * zoom Z crops the centred (W/Z x H/Z) region (pan offset
     * applied, clamped to valid bounds), scales it back to the
     * original size, and the crop+scale run BEFORE the rotate
     * filter. At default zoom (1.0, no pan) the crop is skipped.
     * Flip (hflip/vflip) runs after the crop+scale and BEFORE the
     * rotate — the same order as the preview's View transform
     * (scale, then rotation).
     */
    fun buildRotateFreeCommand(
        inputPath: String,
        outputPath: String,
        angleDeg: Float,
        flipH: Boolean,
        flipV: Boolean,
        zoom: Float,
        panXFrac: Float,
        panYFrac: Float,
        inputW: Int,
        inputH: Int,
        crf: Int = 28,
        hasAudio: Boolean = true
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"; args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters from the output. Rotation is safe: FFmpeg
        // autorotates on decode, so re-encodes bake it into the
        // pixels (verified: 320x240 + rotate -> 240x320, no
        // rotation tag left to lose).
        args += "-map_metadata"; args += "-1"
        args += "-map_chapters"; args += "-1"
        args += "-c:v"; args += "libx264"
        args += "-crf"; args += crf.toString()
        args += "-pix_fmt"; args += "yuv420p"
        val filters = mutableListOf<String>()
        val w = inputW.coerceAtLeast(2)
        val h = inputH.coerceAtLeast(2)
        val evenW = w - (w % 2)
        val evenH = h - (h % 2)
        // Zoom: crop the centred region (pan offset applied),
        // then scale back to the original size.
        if (zoom > 1.001f) {
            val z = zoom.coerceIn(1f, 2f)
            var cw = ((w / z).toInt() / 2 * 2).coerceAtLeast(2)
            var ch = ((h / z).toInt() / 2 * 2).coerceAtLeast(2)
            cw = cw.coerceAtMost(evenW)
            ch = ch.coerceAtMost(evenH)
            val maxX = ((w - cw).coerceAtLeast(0) / 2 * 2)
            val maxY = ((h - ch).coerceAtLeast(0) / 2 * 2)
            val x = (((w - cw) / 2f + panXFrac * cw).toInt() / 2 * 2).coerceIn(0, maxX)
            val y = (((h - ch) / 2f + panYFrac * ch).toInt() / 2 * 2).coerceIn(0, maxY)
            filters += "crop=$cw:$ch:$x:$y"
            filters += "scale=$evenW:$evenH"
        }
        if (flipH) filters += "hflip"
        if (flipV) filters += "vflip"
        // Rotation: normalise to -180..180; output = bounding box.
        var a = angleDeg % 360f
        if (a > 180f) a -= 360f
        if (a < -180f) a += 360f
        if (a != 0f) {
            val rad = Math.toRadians(a.toDouble())
            val cos = Math.abs(Math.cos(rad))
            val sin = Math.abs(Math.sin(rad))
            val ow = ((evenW * cos + evenH * sin).toInt() / 2 * 2).coerceAtLeast(2)
            val oh = ((evenW * sin + evenH * cos).toInt() / 2 * 2).coerceAtLeast(2)
            filters += "rotate=$rad:ow=$ow:oh=$oh:fillcolor=black"
        }
        if (filters.isNotEmpty()) {
            args += "-vf"; args += filters.joinToString(",")
        }
        if (hasAudio) {
            args += "-c:a"; args += "aac"
            args += "-b:a"; args += Presets.AUDIO_BITRATE
        }
        args += outputPath
        return args.toTypedArray()
    }

    fun rotateFree(
        inputPath: String,
        outputPath: String,
        angleDeg: Float,
        flipH: Boolean,
        flipV: Boolean,
        zoom: Float,
        panXFrac: Float,
        panYFrac: Float,
        inputW: Int,
        inputH: Int,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        try {
            executeCommand(
                buildRotateFreeCommand(
                    inputPath, outputPath, angleDeg, flipH, flipV,
                    zoom, panXFrac, panYFrac, inputW, inputH
                ),
                onProgress, token, owner, onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    /**
     * Build the Compress command as an argument ARRAY (argv), not a
     * single String. FFmpegKit's String-command parser splits on
     * spaces and mishandles quoting — that is what produced
     * "Unrecognized option 'preset'" even though the command text
     * was correct. An argv array passes each argument exactly, so
     * no parsing can shift or merge options. This is the robust,
     * correct way to invoke FFmpegKit.
     */
    fun buildCommand(
        inputPath: String,
        outputPath: String,
        crf: Int,
        codec: Codec = Codec.H264,
        preset: String = "",
        hasAudio: Boolean = true,
        resolution: Resolution = Resolution.ORIGINAL
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"; args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters from the output. Rotation is safe: FFmpeg
        // autorotates on decode, so re-encodes bake it into the
        // pixels (verified: 320x240 + rotate -> 240x320, no
        // rotation tag left to lose).
        args += "-map_metadata"; args += "-1"
        args += "-map_chapters"; args += "-1"
        args += "-c:v"; args += codec.ffmpegName
        // "-preset" ONLY when the caller passes one (v0.1.220:
        // Multi's SPEED option). Empty preset = NO "-preset" flag,
        // so libx264 uses its default "medium" — the current
        // behaviour for every other tool (Quick, Advanced, Convert,
        // WhatsApp). The reference app uses "-preset fast", but
        // "fast" trades compression efficiency for speed — on an
        // already-compressed video it produced a BIGGER file (11.7 MB
        // → 12.0 MB). "medium" compresses better (smaller files) at
        // the same CRF. Multi passes "veryfast"/"ultrafast" for
        // speed; the ladder still guarantees the file is never
        // bigger and saves >=10% when possible, so the speed
        // tradeoff is safe there.
        if (preset.isNotEmpty()) {
            args += "-preset"; args += preset
        }
        args += "-crf"; args += crf.toString()
        args += "-pix_fmt"; args += "yuv420p"
        // Resolution: only scale when the user picked one. ORIGINAL
        // adds no filter at all, so the source resolution is kept.
        resolution.scaleFilter?.let { filter ->
            args += "-vf"; args += filter
        }
        // H.265 needs a tag that plays on Android. "hvc1" is the
        // Apple/QuickTime tag — an H.265 MP4 with hvc1 would NOT play
        // in the user's Android gallery (v0.1.17, 50% smaller file
        // that refused to play). "hev1" is the standard Android/MP4
        // tag for HEVC, so we use that. AV1 uses cpu-used 4 (faster,
        // still good quality).
        when (codec) {
            Codec.H265 -> { args += "-tag:v"; args += "hev1" }
            Codec.AV1 -> { args += "-cpu-used"; args += "4" }
            else -> {}
        }
        // Audio ONLY if the input actually has an audio stream.
        // Forcing "-c:a aac" on a video with no audio makes FFmpeg
        // fail. Audio presence is probed up front with FFprobe.
        if (hasAudio) {
            args += "-c:a"; args += "aac"
            args += "-b:a"; args += Presets.AUDIO_BITRATE
        }
        args += outputPath
        return args.toTypedArray()
    }

    /**
     * Build the Convert command: re-encode into another container.
     * Same CRF quality as Compress (CRF 28 default), same preset.
     * WebM uses VP9 + Opus; MP4/MOV/MKV use H.264 + AAC.
     * Resolution is honoured the same way as Compress.
     */
    fun buildConvertCommand(
        inputPath: String,
        outputPath: String,
        format: OutputFormat,
        crf: Int = 28,
        preset: String = Presets.VIDEO_PRESET,
        hasAudio: Boolean = true,
        resolution: Resolution = Resolution.ORIGINAL
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"; args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters from the output. Rotation is safe: FFmpeg
        // autorotates on decode, so re-encodes bake it into the
        // pixels (verified: 320x240 + rotate -> 240x320, no
        // rotation tag left to lose).
        args += "-map_metadata"; args += "-1"
        args += "-map_chapters"; args += "-1"
        args += "-c:v"; args += format.videoCodec
        if (format.videoCodec == "libx264") {
            // No "-preset": libx264's default "medium" compresses better
            // than "fast" (see buildCommand — "fast" made an already
            // compressed video bigger). Best compression wins over speed.
            args += "-crf"; args += crf.toString()
            args += "-pix_fmt"; args += "yuv420p"
        } else {
            // VP9: CRF works the same way (0–63); keep the same value.
            args += "-crf"; args += crf.toString()
            args += "-b:v"; args += "0"
            args += "-pix_fmt"; args += "yuv420p"
        }
        resolution.scaleFilter?.let { filter ->
            args += "-vf"; args += filter
        }
        if (hasAudio) {
            args += "-c:a"; args += format.audioCodec
            args += "-b:a"; args += Presets.AUDIO_BITRATE
        }
        args += outputPath
        return args.toTypedArray()
    }

    /**
     * Build the MP3 command: drop the video, keep the audio.
     * libmp3lame at 192 kbps — good quality, plays everywhere.
     */
    fun buildMp3Command(inputPath: String, outputPath: String): Array<String> {
        return arrayOf(
            "-i", inputPath,
            // Strip source metadata + chapters (see buildCommand).
            "-map_metadata", "-1",
            "-map_chapters", "-1",
            "-vn",
            "-c:a", "libmp3lame",
            "-b:a", "192k",
            outputPath
        )
    }

    // Is the native video engine loadable on this phone?
    // On some Android 15 devices the FFmpeg native libs cannot load
    // (e.g. 16 KB page size). Check once, up front, so a failed load
    // becomes a message instead of a crash.
    private var engineChecked = false
    private var engineOk = false

    fun isEngineAvailable(): Boolean {
        if (engineChecked) return engineOk
        engineChecked = true
        engineOk = try {
            System.loadLibrary("ffmpegkit")
            true
        } catch (_: Throwable) {
            false
        }
        return engineOk
    }

    /**
     * Can THIS phone actually play back a video in the given codec?
     * Encoding is not the problem — FFmpeg can encode H.265 anywhere.
     * Playback is: if the phone has no HEVC decoder, an H.265 file
     * will not play in the gallery or any player that relies on the
     * system codecs. The user proved this: a fresh v0.1.19 compress
     * (hev1 tag) still would not play on their phone, so the tag was
     * never the real cause — the phone simply has no HEVC decoder.
     * Checked with MediaCodecList (system decoders only, not
     * encoders). H.264 ("video/avc") is present on every Android
     * phone, so it is the safe default. H.265 is "video/hevc",
     * AV1 is "video/av01".
     */
    fun isPlaybackSupported(mimeType: String): Boolean {
        return try {
            val codecList = android.media.MediaCodecList(
                android.media.MediaCodecList.REGULAR_CODECS
            )
            codecList.codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.contains(mimeType)
            }
        } catch (_: Throwable) {
            // If the check itself fails, assume H.264 only (the one
            // codec that is guaranteed on every Android phone).
            mimeType == "video/avc"
        }
    }

    fun compress(
        inputPath: String,
        outputPath: String,
        crf: Int,
        codec: Codec = Codec.H264,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        try {
            executeCommand(
                buildCommand(inputPath, outputPath, crf, codec),
                onProgress, token, owner, onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    fun compressWithResolution(
        inputPath: String,
        outputPath: String,
        crf: Int,
        codec: Codec = Codec.H264,
        resolution: Resolution = Resolution.ORIGINAL,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        // v0.1.224: FFmpeg preset, "" = no "-preset" flag (libx264
        // "medium"). Only Multi passes one (its SPEED option);
        // every other caller leaves it "" and is untouched.
        preset: String = "",
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        try {
            executeCommand(
                // v0.1.220: "" = no "-preset" flag (libx264 "medium"),
                // the behaviour before the Multi SPEED option. Only
                // Multi passes a preset; every other caller stays on
                // "medium", untouched.
                buildCommand(inputPath, outputPath, crf, codec, preset, true, resolution),
                onProgress, token, owner, onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    /**
     * Best compression: try the user's settings first; if the result
     * is NOT smaller than the input, automatically escalate to
     * stronger settings until the output IS smaller. The user asked
     * for the best compression — so the app finds it instead of
     * handing back a bigger file or giving up. Attempts, in order:
     * (user CRF, user resolution) → (CRF 33) → (CRF 38) →
     * Stops at the first attempt
     * that saves at least 10% — a 1% saving is not excellent
     * compression, so the ladder keeps going. On success, `onDone` receives
     * (true, note) where note is "" if the user's own settings won,
     * or " (used CRF 33, 720p…)" naming the stronger settings that
     * were needed. On failure, (false, reason).
     */
    fun compressBest(
        inputPath: String,
        outputPath: String,
        inputSize: Long,
        crf: Int,
        codec: Codec = Codec.H264,
        resolution: Resolution = Resolution.ORIGINAL,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        // v0.1.220: FFmpeg preset, "" = no "-preset" flag (libx264
        // "medium", the current behaviour). Only Multi passes one
        // (its SPEED option); Quick and every other caller leave it
        // "" and are untouched.
        preset: String = "",
        // v0.1.350: called ONLY when a stronger attempt really
        // starts (attempt 2..N of N) — the retry popup. Null for
        // every other caller; the ladder itself is unchanged.
        onRetry: ((attempt: Int, total: Int) -> Unit)? = null,
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        // Escalation ladder: each step compresses harder than the last,
        // but NEVER by dropping resolution on its own — resolution is
        // the user's choice, and downscaling loses quality. Only the
        // CRF goes up, at the resolution the user picked.
        val attempts = mutableListOf<Pair<Int, Resolution>>()
        attempts += crf to resolution
        if (crf < 33) attempts += 33 to resolution
        if (crf < 38) attempts += 38 to resolution
        // De-duplicate (e.g. user already picked CRF 33).
        val uniqueAttempts = attempts.distinct()
        runLadderAttempt(inputPath, outputPath, inputSize, codec, uniqueAttempts, 0, null, null, onProgress, onDone, preset = preset, onRetry = onRetry, token = token, owner = owner)
    }

    /**
     * Shared escalation ladder for Compress (best) and WhatsApp
     * Optimize. A rung only WINS if it saves a meaningful amount —
     * at least 10% smaller than the input. A 1% saving is not
     * excellent compression, it just wastes a re-encode, so the
     * ladder keeps escalating (stronger CRF, then lower resolution)
     * until a rung saves 10% or the ladder runs out. Rungs run in
     * order, best quality first, so the first meaningful win is
     * also the highest-quality one. [targetBytes] is WhatsApp's
     * 16 MB limit, or null for plain Compress (no size target).
     * If no rung saves 10%, the smallest file that is still smaller
     * than the input is kept instead. Never hands back a file
     * bigger than the input.
     */
    private fun runLadderAttempt(
        inputPath: String,
        outputPath: String,
        inputSize: Long,
        codec: Codec,
        attempts: List<Pair<Int, Resolution>>,
        index: Int,
        targetBytes: Long?,
        bestFile: java.io.File?,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        preset: String = "",
        onRetry: ((attempt: Int, total: Int) -> Unit)? = null,
        token: Int = 0,
        owner: String = OWNER_SINGLE
    ) {
        if (isCancelled(owner, token)) {
            // Cancelled between attempts (or before the first):
            // never start another encode, clean the kept best.
            try { bestFile?.delete() } catch (_: Throwable) { }
            onDone(false, "Cancelled")
            return
        }
        if (index > 0) {
            try { onRetry?.invoke(index + 1, attempts.size) } catch (_: Throwable) { }
        }
        if (index >= attempts.size) {
            val best = bestFile
            if (best != null && best.exists() && best.length() < inputSize) {
                val bestSize = best.length()
                // v0.1.356 (H7): verify the copy — a storage-
                // full partial copy was reported as success.
                val copiedOk = try {
                    best.copyTo(java.io.File(outputPath), overwrite = true)
                    java.io.File(outputPath).length() == bestSize
                } catch (_: Throwable) { false }
                if (!copiedOk) {
                    try { java.io.File(outputPath).delete() } catch (_: Throwable) { }
                    onDone(false, "Not enough storage — free some space and try again")
                    return
                }
                try { best.delete() } catch (_: Throwable) { }
                val savedPct = ((1.0 - bestSize.toDouble() / inputSize.toDouble()) * 100.0).toInt()
                val note = when {
                    targetBytes != null && bestSize > targetBytes ->
                        " (smallest possible is ${com.hakunaa.app.core.FileUtils.formatSize(bestSize)} — still over ${com.hakunaa.app.core.FileUtils.formatSize(targetBytes)}, send it as a document in WhatsApp)"
                    savedPct < 10 ->
                        " (only $savedPct% smaller — this video is already heavily compressed)"
                    else -> ""
                }
                onDone(true, note)
            } else {
                try { best?.delete() } catch (_: Throwable) { }
                onDone(false, "This video is already as small as it gets — even the strongest settings couldn't shrink it")
            }
            return
        }
        val (crf, resolution) = attempts[index]
        val attemptFile = java.io.File("$outputPath.try$index.mp4")
        try {
            executeCommand(
                buildCommand(inputPath, attemptFile.absolutePath, crf, codec, preset, true, resolution),
                onProgress, token = token, owner = owner
            ) { ok, message ->
                if (!ok) {
                    try { attemptFile.delete() } catch (_: Throwable) { }
                    try { bestFile?.delete() } catch (_: Throwable) { }
                    onDone(false, message)
                    return@executeCommand
                }
                val size = if (attemptFile.exists()) attemptFile.length() else Long.MAX_VALUE
                val fitsTarget = targetBytes == null || size <= targetBytes
                val meaningful = size <= (inputSize * 0.9).toLong()
                when {
                    fitsTarget && meaningful -> {
                        // A real saving at good quality — keep it.
                        // v0.1.356 (H7): verify the copy landed
                        // whole before claiming success.
                        val copiedOk = try {
                            attemptFile.copyTo(java.io.File(outputPath), overwrite = true)
                            java.io.File(outputPath).length() == size
                        } catch (_: Throwable) { false }
                        if (!copiedOk) {
                            try { java.io.File(outputPath).delete() } catch (_: Throwable) { }
                            try { attemptFile.delete() } catch (_: Throwable) { }
                            try { bestFile?.delete() } catch (_: Throwable) { }
                            onDone(false, "Not enough storage — free some space and try again")
                            return@executeCommand
                        }
                        try {
                            attemptFile.delete()
                            bestFile?.delete()
                        } catch (_: Throwable) { }
                        val note = if (index == 0) "" else " (used CRF $crf, ${resolution.label} to get it smaller)"
                        onDone(true, note)
                    }
                    size < inputSize -> {
                        // Smaller but not meaningful yet — remember the
                        // smallest so far, then try harder.
                        var newBest = bestFile
                        if (bestFile == null || size < bestFile.length()) {
                            try { bestFile?.delete() } catch (_: Throwable) { }
                            newBest = attemptFile
                        } else {
                            try { attemptFile.delete() } catch (_: Throwable) { }
                        }
                        runLadderAttempt(inputPath, outputPath, inputSize, codec, attempts, index + 1, targetBytes, newBest, onProgress, onDone, preset = preset, onRetry = onRetry, token = token, owner = owner)
                    }
                    else -> {
                        // Not smaller — discard, try harder.
                        try { attemptFile.delete() } catch (_: Throwable) { }
                        runLadderAttempt(inputPath, outputPath, inputSize, codec, attempts, index + 1, targetBytes, bestFile, onProgress, onDone, preset = preset, onRetry = onRetry, token = token, owner = owner)
                    }
                }
            }
        } catch (t: Throwable) {
            try { attemptFile.delete() } catch (_: Throwable) { }
            try { bestFile?.delete() } catch (_: Throwable) { }
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    /**
     * WhatsApp Optimize: shrink a video until it fits under
     * [targetBytes] (WhatsApp's media limit is 16 MB — anything
     * bigger gets re-compressed by WhatsApp itself, losing quality).
     * Escalation ladder, quality first: CRF 28 → 33 → 38 at original
     * resolution — a video that already fits is NEVER downscaled.
     * 720p/480p only when the file does NOT fit the limit and CRF
     * alone cannot get it under. Stops at the first attempt that
     * fits AND saves at least 10%.
     * If no attempt fits, the SMALLEST attempt is kept anyway
     * (still smaller than the input) with a note that it is still
     * over the limit — send it as a document in WhatsApp instead.
     * Never hands back a file bigger than the input.
     */
    fun compressForWhatsApp(
        inputPath: String,
        outputPath: String,
        inputSize: Long,
        targetBytes: Long,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = "whatsapp"
    ) {
        val token = generationOf(owner)
        // Two-phase ladder, quality first:
        // Phase 1 (always): CRF 28 → 33 → 38 at ORIGINAL resolution.
        //   A file that already fits the limit is NEVER downscaled —
        //   downscaling a fitting video loses quality for nothing.
        // Phase 2 (only when the file does NOT fit the limit):
        //   720p, then 480p, because only a smaller frame can get a
        //   big video under 16 MB at all.
        val attempts = mutableListOf<Pair<Int, Resolution>>()
        attempts += 28 to Resolution.ORIGINAL
        attempts += 33 to Resolution.ORIGINAL
        attempts += 38 to Resolution.ORIGINAL
        if (inputSize > targetBytes) {
            attempts += 33 to Resolution.P720
            attempts += 38 to Resolution.P720
            attempts += 33 to Resolution.P480
            attempts += 38 to Resolution.P480
        }
        runLadderAttempt(inputPath, outputPath, inputSize, Codec.H264, attempts, 0, targetBytes, null, onProgress, onDone, token = token, owner = owner)
    }

    fun convert(
        inputPath: String,
        outputPath: String,
        format: OutputFormat,
        crf: Int = 28,
        resolution: Resolution = Resolution.ORIGINAL,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        try {
            executeCommand(
                buildConvertCommand(inputPath, outputPath, format, crf, Presets.VIDEO_PRESET, true, resolution),
                onProgress, token, owner, onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    fun extractMp3(
        inputPath: String,
        outputPath: String,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        try {
            executeCommand(
                buildMp3Command(inputPath, outputPath),
                onProgress, token, owner, onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    fun rotate(
        inputPath: String,
        outputPath: String,
        mode: RotateMode,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = OWNER_SINGLE
    ) {
        val token = generationOf(owner)
        try {
            executeCommand(
                buildRotateCommand(inputPath, outputPath, mode),
                onProgress, token, owner, onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    /**
     * Shared execution for Compress / Convert / MP3: probe the input
     * with FFprobe (duration for the progress bar, audio presence),
     * then run the exact argv via FFmpegSession (no String parsing).
     * Audio arguments are stripped when the input has no audio
     * stream — forcing "-c:a aac" on a silent video makes FFmpeg
     * fail. For MP3 extraction, a video with no audio fails fast
     * with a clear message instead of an FFmpeg error.
     */
    private fun executeCommand(
        argv: Array<String>,
        onProgress: (Int) -> Unit,
        token: Int,
        owner: String = OWNER_SINGLE,
        onDone: (Boolean, String) -> Unit
    ) {
        // Probe duration first, so the progress bar has a denominator,
        // and check whether the input has an audio stream.
        val inputPath = argv.getOrNull(argv.indexOf("-i") + 1) ?: ""
        var durationMs: Long = 0
        var hasAudio = true
        var inputW = 0
        var inputH = 0
        try {
            val info = com.arthenica.ffmpegkit.FFprobeKit.getMediaInformation(inputPath)
            durationMs = info.mediaInformation?.duration?.toDoubleOrNull()?.times(1000)?.toLong() ?: 0L
            hasAudio = info.mediaInformation?.streams?.any { stream ->
                stream.type?.equals("audio", ignoreCase = true) == true
            } ?: true
            val videoStream = info.mediaInformation?.streams?.firstOrNull { stream ->
                stream.type?.equals("video", ignoreCase = true) == true
            }
            inputW = try { videoStream?.width?.toInt() ?: 0 } catch (_: Throwable) { 0 }
            inputH = try { videoStream?.height?.toInt() ?: 0 } catch (_: Throwable) { 0 }
        } catch (_: Exception) {
            durationMs = 0
            hasAudio = true
        }
        if (isCancelled(owner, token)) {
            // Cancelled while probing — do not start the encode.
            onDone(false, "Cancelled")
            return
        }
        // v0.1.350: odd-dimension safety (641x359 failed H.264
        // with "width not divisible by 2"). Only the dimension
        // rounding is added; every quality parameter is as built.
        val evenArgv = withEvenDimensions(argv, inputW, inputH)
        val isMp3 = evenArgv.contains("-vn")
        if (!hasAudio) {
            if (isMp3) {
                onDone(false, "This video has no audio track to extract")
                return
            }
            // Strip the audio arguments (-c:a <codec> -b:a <bitrate>)
            // so a silent video still compresses/converts fine.
            val stripped = mutableListOf<String>()
            var i = 0
            while (i < evenArgv.size) {
                when (evenArgv[i]) {
                    "-c:a" -> i += 2
                    "-b:a" -> i += 2
                    else -> { stripped += evenArgv[i]; i++ }
                }
            }
            runSession(stripped.toTypedArray(), durationMs, onProgress, onDone, owner)
            return
        }
        runSession(evenArgv, durationMs, onProgress, onDone, owner)
    }

    /** Run one argv via FFmpegSession with progress + real error detail. */
    private fun runSession(
        argv: Array<String>,
        durationMs: Long,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = OWNER_SINGLE
    ) {
        var finished = false
        // Execute via an FFmpegSession built from an argv array (see
        // buildCommand). FFmpegKit.executeAsync(String) only takes a
        // single String and re-parses it, which is what broke the
        // command. FFmpegSession.create(String[], callback) +
        // asyncFFmpegExecute(session) runs the exact argv, no parsing.
        val outputPath = argv.last()
        val session = com.arthenica.ffmpegkit.FFmpegSession.create(argv) { s ->
            finished = true
            unregisterProgress(s.sessionId)
            synchronized(liveSessions) { liveSessions.remove(s.sessionId) }
            // v0.1.356: a success return code with a missing /
            // 0-byte output (storage filled mid-encode) is a
            // failure, never a result.
            val outFile = java.io.File(outputPath)
            val emptyOut = !outFile.exists() || outFile.length() <= 0L
            val ok = ReturnCode.isSuccess(s.returnCode) && !emptyOut
            if (ReturnCode.isSuccess(s.returnCode) && emptyOut) {
                try { outFile.delete() } catch (_: Throwable) { }
            }
            // On failure, show the real FFmpeg error (last lines of the
            // session output) instead of the generic "FFmpeg failed" —
            // otherwise a failure can never be diagnosed from the phone.
            val detail = if (ok) outputPath else if (emptyOut &&
                ReturnCode.isSuccess(s.returnCode)
            ) {
                "Not enough storage — free some space and try again"
            } else {
                val out = s.output ?: ""
                val tail = out.trim().lines().filter { it.isNotBlank() }
                    .takeLast(3).joinToString(" | ").take(300)
                val base = s.failStackTrace?.trim()?.take(200)
                when {
                    tail.isNotBlank() -> tail
                    !base.isNullOrBlank() -> base
                    else -> "FFmpeg failed"
                }
            }
            onDone(ok, detail)
        }
        currentSessionId = session.sessionId
        synchronized(liveSessions) { liveSessions[session.sessionId] = owner }
        registerProgress(session.sessionId) { statistics ->
            if (finished) return@registerProgress
            val time = statistics.time
            if (durationMs > 0 && time > 0) {
                val percent = ((time.toDouble() / durationMs.toDouble()) * 100.0)
                    .toInt().coerceIn(0, 100)
                onProgress(percent)
            }
        }
        com.arthenica.ffmpegkit.FFmpegKitConfig.asyncFFmpegExecute(session)
    }

    /**
     * v0.1.350: make a video encode's output dimensions even.
     * H.264/H.265/VP9 with yuv420p reject odd width/height
     * (641x359 -> "width not divisible by 2"). Rounds DOWN by at
     * most 1px per side via a minimal scale filter chained after
     * any existing -vf; never upscales (except a 1px side, which
     * becomes 2px — the smallest encodable size).
     *
     * Left completely untouched when: both input dimensions are
     * already even (the common case — command byte-identical),
     * the existing filter already guarantees even output
     * (scale=-2:<even> resolutions, even crop), or the command
     * is not a video re-encode (audio-only -vn, stream copy,
     * GIF). Unknown input dims (probe failed) still get the
     * filter — trunc() is a no-op size for even frames and saves
     * an odd frame from failing. Quality params never change.
     * Shared with VideoToolsEngine's encode paths.
     */
    internal fun withEvenDimensions(
        argv: Array<String>, inputW: Int, inputH: Int
    ): Array<String> {
        if (inputW > 0 && inputH > 0 && inputW % 2 == 0 && inputH % 2 == 0) {
            return argv
        }
        if (argv.contains("-vn")) return argv
        val codecIdx = argv.indexOf("-c:v")
        val videoCodec = if (codecIdx >= 0) argv.getOrNull(codecIdx + 1) else null
        if (videoCodec == "copy" || videoCodec == "gif") return argv
        if (argv.contains("-c") && argv.getOrNull(argv.indexOf("-c") + 1) == "copy") {
            return argv
        }
        val vfIdx = argv.indexOf("-vf")
        val existingFilter = if (vfIdx >= 0) argv.getOrNull(vfIdx + 1) ?: "" else ""
        if (existingFilter.contains("scale=-2:")) return argv
        // v0.1.356: orientation-aware resolution filter
        // already guarantees even output.
        if (existingFilter.contains("trunc(min(")) return argv
        val cropMatch = Regex("crop=(\\d+):(\\d+)").find(existingFilter)
        if (cropMatch != null) {
            val cw = cropMatch.groupValues[1].toIntOrNull() ?: 0
            val ch = cropMatch.groupValues[2].toIntOrNull() ?: 0
            if (cw > 0 && ch > 0 && cw % 2 == 0 && ch % 2 == 0) return argv
        }
        if (existingFilter.contains("trunc(iw/2)")) return argv
        val evenScale = "scale=max(2\\,trunc(iw/2)*2):max(2\\,trunc(ih/2)*2)"
        val out = argv.toMutableList()
        if (vfIdx >= 0 && vfIdx + 1 < out.size) {
            out[vfIdx + 1] = if (existingFilter.isEmpty()) {
                evenScale
            } else {
                "$existingFilter,$evenScale"
            }
        } else {
            // Insert before the output path (always the last arg).
            out.add(out.size - 1, "-vf")
            out.add(out.size - 1, evenScale)
        }
        return out.toTypedArray()
    }

    var currentSessionId: Long = 0L
        private set

    /** Cancel only [owner]'s sessions (null = every owner,
     *  for Activity destroy). Other owners' encodes — and
     *  WhatsApp's own session — are never touched. */
    fun cancel(owner: String? = null) {
        val ids: List<Long>
        synchronized(cancelGenerations) {
            if (owner == null) {
                for (o in listOf(OWNER_SINGLE, OWNER_MULTI, "whatsapp")) {
                    cancelGenerations[o] = (cancelGenerations[o] ?: 0) + 1
                }
            } else {
                cancelGenerations[owner] = (cancelGenerations[owner] ?: 0) + 1
            }
        }
        synchronized(liveSessions) {
            ids = liveSessions.entries
                .filter { owner == null || it.value == owner }
                .map { it.key }
            ids.forEach { liveSessions.remove(it) }
        }
        for (id in ids) {
            try { FFmpegKit.cancel(id) } catch (_: Throwable) { }
        }
    }
}
