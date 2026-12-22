package com.hakunaa.app.video

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Statistics
import com.hakunaa.app.core.Presets
import java.io.File

/**
 * Video Tools engine (v0.1.159) — NEW file. All the FFmpeg work the
 * 10 Video Tools need that VideoCompressor does not already do:
 * Convert to 12 formats, audio extract in 5 formats, cut /
 * crop / thumbnail-cover / Advanced compress
 * (CRF-or-bitrate, two-pass, preset, denoise, sharpen).
 *
 * VideoCompressor.kt is NOT touched (user rule: algorithm
 * untouched). The execution pattern here mirrors it exactly:
 * argv array (no String parsing), FFprobe up front for duration
 * + audio presence, FFmpegSession + statistics callback for
 * progress, real FFmpeg error detail on failure.
 */
object VideoToolsEngine {

    data class ProbeInfo(
        val durationMs: Long,
        // DISPLAY dimensions (v0.1.356 H5): swapped when the
        // video carries a 90/270 rotation, matching what the
        // user sees and what FFmpeg autorotate produces.
        // Crop coords / preview aspect / resolution checks
        // built on the raw coded size were wrong (crop could
        // fail) for portrait phone videos.
        val width: Int,
        val height: Int,
        val hasAudio: Boolean,
        val fps: Int = 0, // rounded whole fps from averageFrameRate; 0 = unknown
        val audioCount: Int = 0,
        val subtitleCount: Int = 0,
        val isHdr: Boolean = false,
        val videoCodec: String = ""
    )

    fun probe(path: String): ProbeInfo? {
        return try {
            val info = FFprobeKit.getMediaInformation(path)
            val mi = info.mediaInformation ?: return null
            val durationMs = mi.duration?.toDoubleOrNull()?.times(1000)?.toLong() ?: 0L
            var width = 0
            var height = 0
            var hasAudio = false
            var fps = 0
            var audioCount = 0
            var subtitleCount = 0
            var isHdr = false
            var videoCodec = ""
            var rotation = 0
            try {
                for (stream in mi.streams ?: emptyList()) {
                    val type = stream.type ?: ""
                    if (type.equals("audio", ignoreCase = true)) audioCount++
                    if (type.equals("subtitle", ignoreCase = true)) subtitleCount++
                    if (type.equals("video", ignoreCase = true)) {
                        videoCodec = try { stream.codec ?: "" } catch (_: Throwable) { "" }
                        // HDR transfer (PQ / HLG) from stream
                        // properties; re-encodes are 8-bit SDR,
                        // so callers label this honestly.
                        try {
                            val trc = stream.getStringProperty("color_transfer") ?: ""
                            if (trc.contains("smpte2084", true) ||
                                trc.contains("arib-std-b67", true)
                            ) isHdr = true
                        } catch (_: Throwable) { }
                        // Rotation: legacy tag, else display
                        // matrix side data.
                        try {
                            rotation = stream.tags
                                ?.optString("rotate")?.toIntOrNull() ?: 0
                        } catch (_: Throwable) { }
                        if (rotation == 0) {
                            try {
                                val side = stream.allProperties
                                    ?.optJSONArray("side_data_list")
                                if (side != null) {
                                    for (i in 0 until side.length()) {
                                        val r = side.optJSONObject(i)
                                            ?.optInt("rotation", 0) ?: 0
                                        if (r != 0) { rotation = r; break }
                                    }
                                }
                            } catch (_: Throwable) { }
                        }
                        width = try { stream.width.toInt() } catch (_: Throwable) { 0 }
                        height = try { stream.height.toInt() } catch (_: Throwable) { 0 }
                        // fps from averageFrameRate ("24/1", "30000/1001").
                        // v0.1.207: detect upfront so the FPS picker can
                        // warn when the user picks above the native rate.
                        fps = try {
                            val fr = stream.averageFrameRate ?: ""
                            val parts = fr.split("/")
                            if (parts.size == 2) {
                                val num = parts[0].toDoubleOrNull() ?: 0.0
                                val den = parts[1].toDoubleOrNull() ?: 0.0
                                if (den > 0) kotlin.math.round(num / den).toInt() else 0
                            } else 0
                        } catch (_: Throwable) { 0 }
                    }
                    if (type.equals("audio", ignoreCase = true)) hasAudio = true
                }
            } catch (_: Throwable) {
            }
            // Retriever fallback for rotation (some files
            // carry it only in the container matrix).
            if (rotation == 0 && width > 0) {
                try {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(path)
                        rotation = retriever.extractMetadata(
                            android.media.MediaMetadataRetriever
                                .METADATA_KEY_VIDEO_ROTATION
                        )?.toIntOrNull() ?: 0
                    } finally {
                        try { retriever.release() } catch (_: Throwable) { }
                    }
                } catch (_: Throwable) {
                }
            }
            val rotNorm = ((rotation % 360) + 360) % 360
            val dispW = if (rotNorm == 90 || rotNorm == 270) height else width
            val dispH = if (rotNorm == 90 || rotNorm == 270) width else height
            ProbeInfo(
                durationMs, dispW, dispH, hasAudio, fps,
                audioCount, subtitleCount, isHdr, videoCodec
            )
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Shared execution (mirrors VideoCompressor.runSession).
    // ------------------------------------------------------------------

    // V-M1 (2026-12-06 audit): one global currentSessionId meant
    // cancel() only killed the LATEST session — a thumbnail / frame
    // extraction started after an encode stole the id, so a
    // leave-cancel killed the thumbnail and the encode kept running
    // invisibly. Every live session id is tracked now and cancel()
    // cancels ALL of them. runSession returns its session id so a
    // caller can cancel one run precisely (cancelSession).
    var currentSessionId: Long = 0L
        private set

    private val liveSessionIds = mutableMapOf<Long, String>()

    /** v0.1.350: bumped by [cancel]; each run captures the
     *  current value as its token. A Cancel tapped while
     *  runWithProbe is still probing (no session exists yet)
     *  must not let the encode start a moment later, and a new
     *  run can never revive a cancelled old one. */
    private val cancelGenerations = mutableMapOf<String, Int>()

    private fun generationOf(owner: String): Int =
        synchronized(cancelGenerations) { cancelGenerations[owner] ?: 0 }

    /** Cancel [owner]'s live Engine sessions only (null =
     *  every owner, for Activity destroy). A Multi cancel must
     *  not kill a Single encode/thumbnail and vice versa. */
    fun cancel(owner: String? = null) {
        synchronized(cancelGenerations) {
            if (owner == null) {
                for (o in listOf(
                    VideoCompressor.OWNER_SINGLE,
                    VideoCompressor.OWNER_MULTI
                )) cancelGenerations[o] = (cancelGenerations[o] ?: 0) + 1
            } else {
                cancelGenerations[owner] = (cancelGenerations[owner] ?: 0) + 1
            }
        }
        val ids = synchronized(liveSessionIds) {
            val hit = liveSessionIds.entries
                .filter { owner == null || it.value == owner }
                .map { it.key }
            hit.forEach { liveSessionIds.remove(it) }
            hit
        }
        for (id in ids) {
            try { FFmpegKit.cancel(id) } catch (_: Throwable) { }
        }
    }

    /** Cancel one session only (the id runSession returned). */
    fun cancelSession(sessionId: Long) {
        if (sessionId == 0L) return
        try {
            FFmpegKit.cancel(sessionId)
        } catch (_: Throwable) {
        }
    }

    // V-M1: progress dispatch. The statistics callback is global
    // (one per process) — installing it per runSession meant the
    // LAST starter owned it, so a thumbnail extraction during an
    // encode stole the encode's progress and, when the thumbnail
    // finished, the encode's progress stayed dead. The dispatcher
    // below sends progress to the most recent LIVE run; when that
    // run finishes, the previous live run (if any) gets progress
    // again.
    //
    // 2026-12-13 (Advanced stuck at 0%): the dispatcher must be
    // REINSTALLED on every runSession, not once. Other encode
    // paths install their own global statistics callback, which
    // replaces this dispatcher; a once-flag then left Engine runs
    // (Advanced / Convert / Cutter / Crop / Audio) with no
    // progress callback at all — the encode ran but the dialog
    // stayed at 0%. Reinstalling the same dispatcher per run is
    // safe: it still routes to the most recent live Engine run.
    // v0.1.356: progress routing lives in VideoCompressor's
    // shared sessionId dispatcher — the old last-run-wins
    // dispatcher cross-talked with WhatsApp/Multi encodes.

    private fun stripAudioArgs(argv: Array<String>): Array<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < argv.size) {
            when (argv[i]) {
                "-c:a" -> i += 2
                "-b:a" -> i += 2
                // "-ac 1" (mono) with no audio stream left to apply
                // it to must go too, or FFmpeg can reject the run.
                "-ac" -> i += 2
                else -> {
                    out += argv[i]
                    i++
                }
            }
        }
        return out.toTypedArray()
    }

    /**
     * Probe the input, then run. Audio args are stripped when the
     * input has no audio stream (forcing -c:a on a silent video
     * makes FFmpeg fail). [audioOnly] fails fast with a clear
     * message when there is no audio track to extract.
     */
    fun runWithProbe(
        argv: Array<String>,
        audioOnly: Boolean,
        onProgress: (Int) -> Unit,
        owner: String = VideoCompressor.OWNER_SINGLE,
        onDone: (Boolean, String) -> Unit
    ) {
        val token = generationOf(owner)
        val inputPath = argv.getOrNull(argv.indexOf("-i") + 1) ?: ""
        var durationMs = 0L
        var hasAudio = true
        var inputW = 0
        var inputH = 0
        try {
            val p = probe(inputPath)
            if (p != null) {
                durationMs = p.durationMs
                hasAudio = p.hasAudio
                inputW = p.width
                inputH = p.height
            }
        } catch (_: Throwable) {
        }
        if (generationOf(owner) != token) {
            onDone(false, "Cancelled")
            return
        }
        // v0.1.356: early storage check — fail at once with
        // a clear message instead of after a long encode.
        try {
            val outParent = java.io.File(argv.last()).parentFile
            val free = outParent?.usableSpace ?: Long.MAX_VALUE
            // v0.1.358 (M9): free==0 (full disk) used to pass;
            // big jobs also need headroom beyond 20 MB.
            val inputBytes = try {
                java.io.File(inputPath).length()
            } catch (_: Throwable) { 0L }
            val needBytes = maxOf(
                20L * 1024 * 1024,
                minOf(inputBytes / 2, 256L * 1024 * 1024)
            )
            if (outParent != null && outParent.exists() &&
                free < needBytes
            ) {
                onDone(false, "Not enough storage — free some space and try again")
                return
            }
        } catch (_: Throwable) {
        }
        // v0.1.350: odd-dimension safety for every Engine encode
        // (Convert 12, Advanced, Crop, Smart via runWithProbe):
        // round down at most 1px/side, quality params unchanged,
        // even inputs byte-identical. See
        // VideoCompressor.withEvenDimensions.
        val evenArgv = VideoCompressor.withEvenDimensions(argv, inputW, inputH)
        if (!hasAudio) {
            if (audioOnly) {
                onDone(false, "This video has no audio track to extract")
                return
            }
            runSession(stripAudioArgs(evenArgv), durationMs, onProgress, onDone, owner)
            return
        }
        runSession(evenArgv, durationMs, onProgress, onDone, owner)
    }

    fun runSession(
        argv: Array<String>,
        durationMs: Long,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        owner: String = VideoCompressor.OWNER_SINGLE
    ): Long {
        val outputPath = argv.last()
        // V-M2: no probe duration (probe failed, or a single frame)
        // — signal indeterminate (-1) once, so the UI shows
        // "Working…" instead of a progress bar frozen at 0%.
        if (durationMs <= 0) {
            try {
                onProgress(-1)
            } catch (_: Throwable) {
            }
        }
        val session = FFmpegSession.create(argv) { s ->
            val sid = s.sessionId
            synchronized(liveSessionIds) { liveSessionIds.remove(sid) }
            VideoCompressor.unregisterProgress(sid)
            // v0.1.356: success code + missing/0-byte output
            // (storage full) is a failure. /dev/null (two-pass
            // pass 1) and %03d thumbnail patterns are exempt —
            // their callers validate the real files.
            val outFile = File(outputPath)
            val emptyOut = outputPath != "/dev/null" &&
                !outputPath.contains("%") &&
                (!outFile.exists() || outFile.length() <= 0L)
            val ok = ReturnCode.isSuccess(s.returnCode) && !emptyOut
            if (ReturnCode.isSuccess(s.returnCode) && emptyOut) {
                try { outFile.delete() } catch (_: Throwable) { }
            }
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
        synchronized(liveSessionIds) { liveSessionIds[session.sessionId] = owner }
        currentSessionId = session.sessionId
        VideoCompressor.registerProgress(session.sessionId) { statistics ->
            val time = statistics.time
            if (durationMs > 0 && time > 0) {
                val percent = ((time.toDouble() / durationMs.toDouble()) * 100.0)
                    .toInt().coerceIn(0, 100)
                try { onProgress(percent) } catch (_: Throwable) { }
            }
        }
        FFmpegKitConfig.asyncFFmpegExecute(session)
        return session.sessionId
    }

    // ------------------------------------------------------------------
    // Convert — 12 formats (user 2026-11-24: MTS removed, same as
    // TS; most-used first — MP4, MKV, MOV, WebM...).
    // ------------------------------------------------------------------

    enum class ConvertFormat(
        val label: String,
        val extension: String,
        val videoCodec: String,
        val audioCodec: String,
        val mime: String,
        val qualityArg: String,
        val isGif: Boolean = false,
        /** Shown in the Convert details box: spec + where it plays. */
        val details: String = ""
    ) {
        MP4("MP4", "mp4", "libx264", "aac", "video/mp4", "crf", false,
            "H.264 video + AAC audio. Best quality for its size — small file, sharp picture. Plays everywhere: Android, iPhone, Windows, Mac, YouTube, WhatsApp, Instagram. The safest choice for sharing."),
        MKV("MKV", "mkv", "libx264", "aac", "video/x-matroska", "crf", false,
            "H.264 video + AAC audio in an open container. Same quality as MP4, keeps more detail for archiving. Best for VLC, Android and PC. Does not play in iPhone Photos."),
        MOV("MOV", "mov", "libx264", "aac", "video/quicktime", "crf", false,
            "Apple QuickTime. H.264 video + AAC audio. Best for iPhone, Mac, Final Cut Pro and iMovie. Plays on Android and Windows too, but MP4 is safer for sharing."),
        WEBM("WebM", "webm", "libvpx-vp9", "libopus", "video/webm", "vp9", false,
            "Open web format. VP9 video + Opus audio. Small size with good quality. Best for websites, Chrome and web players. Not supported on iPhone Photos."),
        AVI("AVI", "avi", "mpeg4", "libmp3lame", "video/x-msvideo", "qv", false,
            "Classic Windows container. MPEG-4 video + MP3 audio. Works on most players and old devices. Larger files than MP4 for the same quality."),
        WMV("WMV", "wmv", "wmv2", "wmav2", "video/x-ms-wmv", "qv", false,
            "Windows Media Video. Best for Windows Media Player and old Windows apps. Good compression, but limited support on phones and Mac."),
        FLV("FLV", "flv", "libx264", "aac", "video/x-flv", "crf", false,
            "Flash Video, an old web format. H.264 + AAC, small size. Flash is dead now, so very limited support. Use only for old websites that still need it."),
        MPG("MPG", "mpg", "mpeg2video", "mp2", "video/mpeg", "qv", false,
            "MPEG-1/2, the DVD standard. MPEG-2 video + MP2 audio. Plays on most players and DVD players. Larger files and older quality than MP4."),
        GP3("3GP", "3gp", "mpeg4", "aac", "video/3gpp", "qv", false,
            "Old mobile format (3GPP). MPEG-4 + AAC. Very small size, made for old phones and slow networks. Lower quality — use only for very old devices."),
        M4V("M4V", "m4v", "libx264", "aac", "video/x-m4v", "crf", false,
            "Apple iTunes format, same as MP4. H.264 video + AAC audio. Best for iPhone, iPad, Apple TV and iTunes. Plays on Android too."),
        TS("TS", "ts", "libx264", "aac", "video/mp2t", "crf", false,
            "MPEG transport stream, used for TV broadcast and recording. H.264 + AAC. Plays on VLC and Android. Best for TV recordings, not for sharing."),
        GIF("GIF", "gif", "gif", "", "image/gif", "gif", true,
            "480px looping animation, no sound. Share as a short silent clip on WhatsApp and social media. Small, but no audio and lower quality than video.")
    }

    fun buildConvert12Command(
        inputPath: String,
        outputPath: String,
        format: ConvertFormat,
        crf: Int = 28,
        resolution: VideoCompressor.Resolution = VideoCompressor.Resolution.ORIGINAL,
        hasAudio: Boolean = true
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"
        args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters. Rotation is safe: re-encodes bake it in via
        // FFmpeg autorotate; stream-copy paths keep the display
        // matrix, which is not metadata (verified with ffprobe).
        args += "-map_metadata"
        args += "-1"
        args += "-map_chapters"
        args += "-1"
        if (format.isGif) {
            // GIF: no audio, 12 fps, 480px wide (keeps the file
            // small; resolution choice does not apply to GIF).
            args += "-vf"
            args += "fps=12,scale=480:-1:flags=lanczos"
            args += "-c:v"
            args += "gif"
            args += "-an"
            args += outputPath
            return args.toTypedArray()
        }
        args += "-c:v"
        args += format.videoCodec
        when (format.qualityArg) {
            "crf" -> {
                args += "-crf"
                args += crf.toString()
                args += "-pix_fmt"
                args += "yuv420p"
            }
            "vp9" -> {
                args += "-crf"
                args += crf.toString()
                args += "-b:v"
                args += "0"
                args += "-pix_fmt"
                args += "yuv420p"
            }
            else -> {
                // mpeg4 / wmv2 / mpeg2video: no CRF — -q:v 3 is
                // good quality for these older codecs.
                args += "-q:v"
                args += "3"
            }
        }
        resolution.scaleFilter?.let { filter ->
            args += "-vf"
            args += filter
        }
        if (hasAudio) {
            args += "-c:a"
            args += format.audioCodec
            args += "-b:a"
            args += Presets.AUDIO_BITRATE
        }
        args += outputPath
        return args.toTypedArray()
    }

    fun convert12(
        inputPath: String,
        outputPath: String,
        format: ConvertFormat,
        resolution: VideoCompressor.Resolution = VideoCompressor.Resolution.ORIGINAL,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        try {
            runWithProbe(
                buildConvert12Command(inputPath, outputPath, format, 28, resolution, true),
                false, onProgress, onDone = onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    // ------------------------------------------------------------------
    // Video to Audio — 5 formats.
    // ------------------------------------------------------------------

    enum class AudioFormat(
        val label: String,
        val extension: String,
        val codec: String,
        val mime: String,
        val needsBitrate: Boolean
    ) {
        MP3("MP3", "mp3", "libmp3lame", "audio/mpeg", true),
        M4A("M4A", "m4a", "aac", "audio/mp4", true),
        WAV("WAV", "wav", "pcm_s16le", "audio/wav", false),
        OGG("OGG", "ogg", "libopus", "audio/ogg", true),
        FLAC("FLAC", "flac", "flac", "audio/flac", false)
    }

    fun buildAudioCommand(
        inputPath: String,
        outputPath: String,
        format: AudioFormat
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"
        args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters. Rotation is safe: re-encodes bake it in via
        // FFmpeg autorotate; stream-copy paths keep the display
        // matrix, which is not metadata (verified with ffprobe).
        args += "-map_metadata"
        args += "-1"
        args += "-map_chapters"
        args += "-1"
        args += "-vn"
        args += "-c:a"
        args += format.codec
        if (format.needsBitrate) {
            args += "-b:a"
            args += "192k"
        }
        args += outputPath
        return args.toTypedArray()
    }

    fun extractAudio(
        inputPath: String,
        outputPath: String,
        format: AudioFormat,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        try {
            runWithProbe(
                buildAudioCommand(inputPath, outputPath, format),
                true, onProgress, onDone = onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    // ------------------------------------------------------------------
    // Cutter (stream copy, no re-encode). Split was removed
    // from Cutter (audit M-V6) — buildSplitCommand / split are gone.
    // ------------------------------------------------------------------

    fun buildCutCommand(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        endMs: Long
    ): Array<String> {
        return arrayOf(
            "-ss", (startMs / 1000.0).toString(),
            "-to", (endMs / 1000.0).toString(),
            "-i", inputPath,
            // Strip metadata + chapters; stream copy keeps the
            // rotation display matrix (not metadata, verified).
            "-map_metadata", "-1",
            "-map_chapters", "-1",
            "-c", "copy",
            // v0.1.261 (user phone test 2026-12-04): stream-copy cuts
            // sometimes played with no audio and froze. Root cause:
            // input seeking (-ss before -i) lands on a keyframe and
            // the audio / video tracks keep their original (non-zero,
            // mismatched) start timestamps, so ExoPlayer cannot sync
            // them — audio drops out and the video stalls. make_zero
            // shifts every timestamp so the clip starts cleanly at 0.
            // Cut points and speed are unchanged (still stream copy).
            "-avoid_negative_ts", "make_zero",
            outputPath
        )
    }

    fun cut(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        endMs: Long,
        durationMs: Long,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        try {
            // V-M6: stream-copy statistics time restarts at 0 for
            // the CLIP, so the progress denominator must be the clip
            // length (endMs - startMs), not the full video duration
            // — the old denominator capped a 10 s clip from a 120 s
            // video near 8% and then jumped to "Done". The encode
            // command itself is unchanged (still stream copy).
            val clipMs = (endMs - startMs).coerceAtLeast(0L)
            runSession(buildCutCommand(inputPath, outputPath, startMs, endMs), clipMs, onProgress, onDone)
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    // ------------------------------------------------------------------
    // Crop — centered crop to an aspect, re-encoded at CRF 28.
    // ------------------------------------------------------------------

    fun buildCropCommand(
        inputPath: String,
        outputPath: String,
        cropW: Int,
        cropH: Int,
        x: Int,
        y: Int,
        hasAudio: Boolean = true
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"
        args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters. Rotation is safe: re-encodes bake it in via
        // FFmpeg autorotate; stream-copy paths keep the display
        // matrix, which is not metadata (verified with ffprobe).
        args += "-map_metadata"
        args += "-1"
        args += "-map_chapters"
        args += "-1"
        args += "-vf"
        args += "crop=$cropW:$cropH:$x:$y"
        args += "-c:v"
        args += "libx264"
        args += "-crf"
        args += "28"
        args += "-pix_fmt"
        args += "yuv420p"
        if (hasAudio) {
            args += "-c:a"
            args += "copy"
        }
        args += outputPath
        return args.toTypedArray()
    }

    fun crop(
        inputPath: String,
        outputPath: String,
        cropW: Int,
        cropH: Int,
        x: Int,
        y: Int,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        try {
            runWithProbe(
                buildCropCommand(inputPath, outputPath, cropW, cropH, x, y, true),
                false, onProgress, onDone = onDone
            )
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    // ------------------------------------------------------------------
    // Thumbnail — extract one frame, then attach it as the cover.
    // ------------------------------------------------------------------

    fun buildFrameCommand(
        inputPath: String,
        outputJpg: String,
        timeMs: Long
    ): Array<String> {
        return arrayOf(
            "-ss", (timeMs / 1000.0).toString(),
            "-i", inputPath,
            "-map_metadata", "-1",
            "-map_chapters", "-1",
            "-frames:v", "1",
            "-q:v", "2",
            outputJpg
        )
    }

    fun extractFrame(
        inputPath: String,
        outputJpg: String,
        timeMs: Long,
        onDone: (Boolean, String) -> Unit
    ) {
        try {
            // Single frame: no progress denominator needed.
            runSession(buildFrameCommand(inputPath, outputJpg, timeMs), 0L, {}, onDone)
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }

    /** Extract [count] evenly-spaced JPEG frames (~160px wide) for
     * the Cutter timeline (v0.1.198 Fix 6). One FFmpeg run with
     * -vf fps=<count/duration> writes thumb_001.jpg … into
     * [outputDir]; onDone gets the files that exist, sorted.
     * onDone runs on the FFmpeg callback thread — the caller must
     * post to the UI thread. Never throws; failure = empty list
     * (the timeline falls back to a plain strip). */
    fun extractThumbnails(
        inputPath: String,
        outputDir: File,
        count: Int,
        durationMs: Long,
        onDone: (List<File>) -> Unit
    ) {
        try {
            outputDir.mkdirs()
            val fps = if (durationMs > 0 && count > 0) {
                count.toDouble() / (durationMs / 1000.0)
            } else 0.1
            val pattern = File(outputDir, "thumb_%03d.jpg").absolutePath
            val argv = arrayOf(
                "-i", inputPath,
                "-map_metadata", "-1",
                "-map_chapters", "-1",
                "-vf", "fps=${"%.4f".format(fps)},scale=160:-1",
                "-q:v", "5",
                pattern
            )
            runSession(argv, 0L, {}, { ok, _ ->
                val files = if (ok) {
                    outputDir.listFiles()
                        ?.filter { it.name.startsWith("thumb_") && it.name.endsWith(".jpg") }
                        ?.sortedBy { it.name } ?: emptyList()
                } else emptyList()
                onDone(files)
            })
        } catch (t: Throwable) {
            onDone(emptyList())
        }
    }

    /** Generic attach-cover command (probe unavailable):
     *  main video + audio + cover only. v0.1.364 (M10): the
     *  old "-map 0 -c copy" copied EVERY stream into the MP4 —
     *  an MKV's subtitle track (subrip/ASS copy is illegal in
     *  MP4) or data/attachment track made FFmpeg fail with a
     *  raw muxer error. Selective mapping can never hit that. */
    fun buildAttachCoverCommand(
        inputPath: String,
        coverJpg: String,
        outputPath: String
    ): Array<String> {
        return arrayOf(
            "-i", inputPath,
            "-i", coverJpg,
            // Strip metadata + chapters; stream copy keeps the
            // rotation display matrix (not metadata, verified).
            "-map_metadata", "-1",
            "-map_chapters", "-1",
            "-map", "0:v:0",
            "-map", "1:v:0",
            "-map", "0:a?",
            "-c", "copy",
            "-c:v:1", "png",
            "-disposition:v:1", "attached_pic",
            outputPath
        )
    }

    /** Attach [coverJpg] as the video's cover, keeping every
     *  track MP4 can hold (v0.1.364, M10):
     *  - main video + MP4-compatible audio: stream copy;
     *  - text subtitles (subrip/ASS/SSA/WebVTT/mov_text):
     *    converted to mov_text, the MP4 subtitle format;
     *  - audio MP4 cannot hold (e.g. Vorbis): converted to AAC;
     *  - image subtitles, data and attachment tracks, extra
     *    video tracks: dropped, and DISCLOSED in the success
     *    message ("" when nothing was dropped/converted).
     *  Failure messages are plain language, never the raw
     *  FFmpeg tail. Stream-copy quality is unchanged. */
    fun attachCover(
        inputPath: String,
        coverJpg: String,
        outputPath: String,
        onDone: (Boolean, String) -> Unit
    ) {
        // Probe + plan on a background thread (FFprobe is
        // synchronous; the caller is a UI click handler).
        Thread {
        try {
            val plan = buildAttachCoverPlan(inputPath, coverJpg, outputPath)
            if (plan == null) {
                onDone(false, "This video could not be read")
                return@Thread
            }
            runSession(plan.first, 0L, {}, { ok, detail ->
                when {
                    ok -> onDone(true, plan.second)
                    detail.contains("Not enough storage") -> onDone(false, detail)
                    else -> onDone(
                        false,
                        "This video's tracks could not be put into an MP4. " +
                            "Try Convert to MP4 first, then set the cover."
                    )
                }
            })
        } catch (_: Throwable) {
            onDone(false, "Could not set the cover. Please try again.")
        }
        }.start()
    }

    /** Probe [inputPath] and build the selective-mapping
     *  command + disclosure note, or null when the file has
     *  no readable main video stream. Probe failure falls
     *  back to the generic selective command (never the old
     *  map-everything copy), with an honest note. */
    private fun buildAttachCoverPlan(
        inputPath: String,
        coverJpg: String,
        outputPath: String
    ): Pair<Array<String>, String>? {
        data class StreamInfo(
            val index: Int, val type: String,
            val codec: String, val attachedPic: Boolean
        )
        val streams = mutableListOf<StreamInfo>()
        var probed = false
        try {
            val info = FFprobeKit.getMediaInformation(inputPath)
            val list = info.mediaInformation?.streams
            if (list != null) {
                probed = true
                for ((pos, stream) in list.withIndex()) {
                    val idx = try {
                        stream.allProperties?.optInt("index", pos) ?: pos
                    } catch (_: Throwable) { pos }
                    val attached = try {
                        (stream.allProperties
                            ?.optJSONObject("disposition")
                            ?.optInt("attached_pic", 0) ?: 0) != 0
                    } catch (_: Throwable) { false }
                    streams += StreamInfo(
                        idx,
                        (stream.type ?: "").lowercase(),
                        (stream.codec ?: "").lowercase(),
                        attached
                    )
                }
            }
        } catch (_: Throwable) {
        }
        if (!probed || streams.isEmpty()) {
            return buildAttachCoverCommand(inputPath, coverJpg, outputPath) to
                "Extra tracks (subtitles/data) were not kept."
        }
        val mainVideo = streams.firstOrNull {
            it.type == "video" && !it.attachedPic
        } ?: return null
        val notes = mutableListOf<String>()
        val args = mutableListOf(
            "-i", inputPath,
            "-i", coverJpg,
            "-map_metadata", "-1",
            "-map_chapters", "-1",
            "-map", "0:${mainVideo.index}",
            "-map", "1:v:0"
        )
        val codecArgs = mutableListOf("-c:v:0", "copy", "-c:v:1", "png")
        // Audio: copy what MP4 holds, convert the rest to AAC.
        val mp4Audio = setOf("aac", "mp3", "ac3", "eac3", "alac")
        var audioOut = 0
        var audioConverted = false
        for (stream in streams.filter { it.type == "audio" }) {
            args += "-map"; args += "0:${stream.index}"
            if (stream.codec in mp4Audio) {
                codecArgs += "-c:a:$audioOut"; codecArgs += "copy"
            } else {
                codecArgs += "-c:a:$audioOut"; codecArgs += "aac"
                codecArgs += "-b:a:$audioOut"; codecArgs += "192k"
                audioConverted = true
            }
            audioOut++
        }
        if (audioConverted) notes += "Audio converted to AAC for MP4."
        // Subtitles: text formats convert to mov_text; image
        // subtitles (PGS/DVD/DVB) cannot go into MP4 at all.
        val textSubs = setOf("subrip", "ass", "ssa", "webvtt", "mov_text", "text")
        var subOut = 0
        var subDropped = 0
        var subStyled = false
        for (stream in streams.filter { it.type == "subtitle" }) {
            if (stream.codec in textSubs) {
                args += "-map"; args += "0:${stream.index}"
                codecArgs += "-c:s:$subOut"; codecArgs += "mov_text"
                if (stream.codec == "ass" || stream.codec == "ssa") {
                    subStyled = true
                }
                subOut++
            } else {
                subDropped++
            }
        }
        if (subDropped > 0) {
            notes += "$subDropped subtitle track" +
                (if (subDropped == 1) "" else "s") +
                " could not be kept in MP4."
        }
        if (subStyled) notes += "Subtitle styling was simplified."
        // Data / attachment / extra-video tracks: dropped.
        // The old attached picture is replaced by the new
        // cover — that is the point of the tool, no note.
        val otherDropped = streams.count {
            it !== mainVideo && !it.attachedPic &&
                it.type != "audio" && it.type != "subtitle"
        }
        if (otherDropped > 0) {
            notes += "Extra data/video tracks were not kept."
        }
        args += codecArgs
        args += "-disposition:v:1"; args += "attached_pic"
        args += outputPath
        return args.toTypedArray() to notes.joinToString(" ")
    }

    // ------------------------------------------------------------------
    // Advanced compress — CRF mode OR bitrate mode (alternative),
    // preset, resolution, FPS, codec, audio, two-pass (bitrate
    // mode only), denoise + sharpen. All in one FFmpeg command.
    // ------------------------------------------------------------------

    data class AdvancedOptions(
        val crf: Int,
        val useBitrate: Boolean,
        // v0.1.216 (user 2026-12-01 11:06 IST): bitrate is now a
        // Double (Mbps), not Int — the user must be able to enter
        // float values like 0.1 Mbps (the original here is 0.23
        // Mbps, so whole-number Mbps are useless). FFmpeg accepts
        // decimal bitrates ("0.23M", "0.1M") natively, and the
        // "-b:v" arg below is unchanged ("${bitrate}M") — only
        // the value's type changed, not the encode command.
        val bitrateMbps: Double,
        val resolution: VideoCompressor.Resolution,
        val fps: Int, // 0 = original
        val codec: VideoCompressor.Codec,
        val audioKeep: Boolean,
        val audioBitrate: String,
        val twoPass: Boolean,
        val format: String, // mp4 / mkv / mov
        val preset: String, // ultrafast / fast / medium / slow
        val denoise: Boolean,
        val sharpen: Boolean,
        // v0.1.204 Advanced redesign: audio format (aac / opus)
        // and audio channels (2 = stereo, 1 = mono). Defaults keep
        // every existing call site working unchanged.
        val audioCodec: String = "aac",
        val audioChannels: Int = 2
    )

    fun advancedVideoFilter(opts: AdvancedOptions): String {
        val parts = mutableListOf<String>()
        opts.resolution.scaleFilter?.let { parts += it }
        if (opts.denoise) parts += "hqdn3d=4:3:6:4.5"
        if (opts.sharpen) parts += "unsharp=5:5:0.8:5:5:0.0"
        return parts.joinToString(",")
    }

    fun buildAdvancedCommand(
        inputPath: String,
        outputPath: String,
        opts: AdvancedOptions,
        hasAudio: Boolean = true,
        pass: Int = 0, // 0 = single pass, 1/2 = two-pass stage
        passLogFile: String = ""
    ): Array<String> {
        val args = mutableListOf<String>()
        args += "-i"
        args += inputPath
        // Strip source metadata (title / location / dates) and
        // chapters. Rotation is safe: re-encodes bake it in via
        // FFmpeg autorotate; stream-copy paths keep the display
        // matrix, which is not metadata (verified with ffprobe).
        args += "-map_metadata"
        args += "-1"
        args += "-map_chapters"
        args += "-1"
        val filter = advancedVideoFilter(opts)
        if (filter.isNotEmpty()) {
            args += "-vf"
            args += filter
        }
        args += "-c:v"
        args += opts.codec.ffmpegName
        args += "-preset"
        args += opts.preset
        if (opts.useBitrate) {
            args += "-b:v"
            args += "${opts.bitrateMbps}M"
            if (pass > 0) {
                args += "-pass"
                args += pass.toString()
                args += "-passlogfile"
                args += passLogFile
            }
        } else {
            args += "-crf"
            args += opts.crf.toString()
        }
        args += "-pix_fmt"
        args += "yuv420p"
        // hev1 is the Android/MP4 tag for HEVC — only for MP4
        // output. MKV/MOV do not use it.
        if (opts.codec == VideoCompressor.Codec.H265 && opts.format == "mp4") {
            args += "-tag:v"
            args += "hev1"
        }
        if (opts.fps > 0) {
            args += "-r"
            args += opts.fps.toString()
        }
        if (pass == 1) {
            // Pass 1: no audio, output discarded.
            args += "-an"
            args += "-f"
            args += "null"
            args += "/dev/null"
            return args.toTypedArray()
        }
        if (hasAudio && opts.audioKeep) {
            args += "-c:a"
            // Opus only when the user picked it (libopus); otherwise
            // the existing AAC behaviour, unchanged.
            args += if (opts.audioCodec == "opus") "libopus" else "aac"
            args += "-b:a"
            args += opts.audioBitrate
            if (opts.audioChannels == 1) {
                args += "-ac"
                args += "1"
            }
        } else if (!opts.audioKeep) {
            // 2026-12-13 verify: "No audio" must say so explicitly.
            // Without -an FFmpeg picks a default audio encoder for
            // the container and the output KEEPS its audio.
            args += "-an"
        }
        args += outputPath
        return args.toTypedArray()
    }

    fun advanced(
        inputPath: String,
        outputPath: String,
        opts: AdvancedOptions,
        cacheDir: File,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String) -> Unit,
        // V-H1: checked before pass 2 starts — if the user left /
        // cancelled during pass 1, pass 2 must not start for a
        // discarded run. Progress scaling only, no encode change.
        isCancelled: (() -> Boolean)? = null
    ) {
        try {
            val useTwoPass = opts.useBitrate && opts.twoPass
            if (!useTwoPass) {
                runWithProbe(
                    buildAdvancedCommand(inputPath, outputPath, opts, true),
                    false, onProgress, onDone = onDone
                )
                return
            }
            // Two-pass: pass 1 analyzes (output discarded), pass 2
            // encodes with the smart bit distribution.
            val logFile = File(cacheDir, "twopass_${System.currentTimeMillis()}").absolutePath
            // v0.1.260 (audit L-V3): the pass log files are cleaned on
            // EVERY exit — pass-1 failure used to leak them (only the
            // pass-2 callback deleted them).
            fun cleanPassLogs() {
                try {
                    File("$logFile-0.log").delete()
                    File("$logFile-0.log.mbtree").delete()
                } catch (_: Throwable) {
                }
            }
            val pass1 = buildAdvancedCommand(inputPath, outputPath, opts, true, 1, logFile)
            // V-M8: the two passes used to share one 0–100 scale, so
            // progress reset 100% → 0% between passes. Pass 1 now
            // reports 0–50% and pass 2 reports 50–100%.
            // V-M2: pass the -1 indeterminate signal through
            // unchanged (-1 / 2 would be 0 and lose it).
            runWithProbe(pass1, false, { p -> if (p < 0) onProgress(-1) else onProgress((p / 2).coerceIn(0, 50)) }) { ok1, msg1 ->
                if (!ok1) {
                    cleanPassLogs()
                    onDone(false, msg1)
                    return@runWithProbe
                }
                if (isCancelled?.invoke() == true) {
                    cleanPassLogs()
                    onDone(false, "Cancelled")
                    return@runWithProbe
                }
                val pass2 = buildAdvancedCommand(inputPath, outputPath, opts, true, 2, logFile)
                runWithProbe(pass2, false, { p -> if (p < 0) onProgress(-1) else onProgress((50 + p / 2).coerceIn(50, 100)) }) { ok2, msg2 ->
                    cleanPassLogs()
                    onDone(ok2, msg2)
                }
            }
        } catch (t: Throwable) {
            onDone(false, t.message ?: "Video engine failed to start")
        }
    }
}
