package com.hakunaa.app.video

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.femilaa.app.R
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import java.io.File
import com.hakunaa.app.core.StatusBar

class VideoCompressActivity : AppCompatActivity() {
    private var inputUri: Uri? = null
    private var inputSize: Long = -1
    private var selectedCrf = 28

    private enum class Mode { COMPRESS, CONVERT, MP3, ROTATE }
    private var mode = Mode.COMPRESS

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            inputUri = uri
            if (uri != null) {
                inputSize = FileUtils.fileSize(contentResolver, uri)
                findViewById<TextView>(R.id.tvFile).text =
                    "${FileUtils.fileName(contentResolver, uri)} — ${FileUtils.formatSize(inputSize)}"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_compress)

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

        findViewById<RadioGroup>(R.id.rgPresets).setOnCheckedChangeListener { _, id ->
            selectedCrf = when (id) {
                R.id.rbHigh -> 23
                R.id.rbSmall -> 33
                R.id.rbSmallest -> 38
                R.id.rbUserDefault -> 24
                else -> 28
            }
        }
        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, id ->
            mode = when (id) {
                R.id.rbModeConvert -> Mode.CONVERT
                R.id.rbModeMp3 -> Mode.MP3
                R.id.rbModeRotate -> Mode.ROTATE
                else -> Mode.COMPRESS
            }
            updateModeUi()
        }
        findViewById<Button>(R.id.btnPickVideo).setOnClickListener { pickVideo.launch("video/*") }
        findViewById<Button>(R.id.btnCompress).setOnClickListener { startAction() }
        updateModeUi()
        applyCodecSupport()
    }

    /**
     * Hide/disable codecs this phone cannot play back. Encoding an
     * H.265 file is easy, but if the phone has no HEVC decoder the
     * result will never play — the user proved it with a fresh
     * v0.1.19 compress (hev1 tag) that still would not play. So a
     * codec the phone cannot decode is not offered at all, and the
     * selection falls back to H.264, which plays on every Android
     * phone. This is what "best on Android" means: a video that
     * actually plays.
     */
    private fun applyCodecSupport() {
        val rgCodec = findViewById<RadioGroup>(R.id.rgCodec)
        val rbH265 = findViewById<android.widget.RadioButton>(R.id.rbH265)
        val rbAV1 = findViewById<android.widget.RadioButton>(R.id.rbAV1)
        if (!VideoCompressor.isPlaybackSupported("video/hevc")) {
            rbH265.isEnabled = false
            rbH265.text = "H.265 (not supported on this phone)"
            if (rgCodec.checkedRadioButtonId == R.id.rbH265) {
                rgCodec.check(R.id.rbH264)
            }
        }
        if (!VideoCompressor.isPlaybackSupported("video/av01")) {
            rbAV1.isEnabled = false
            rbAV1.text = "AV1 (not supported on this phone)"
            if (rgCodec.checkedRadioButtonId == R.id.rbAV1) {
                rgCodec.check(R.id.rbH264)
            }
        }
    }

    /** Show only the option groups that apply to the selected mode. */
    private fun updateModeUi() {
        // Toggle the whole cards (not just the inner layouts) so no
        // empty card is left showing when a group is hidden.
        val compressOptions = findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardCompressOptions)
        val formatOptions = findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardFormatOptions)
        val resolutionOptions = findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardResolutionOptions)
        val rotateOptions = findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardRotateOptions)
        val actionButton = findViewById<Button>(R.id.btnCompress)
        when (mode) {
            Mode.COMPRESS -> {
                compressOptions.visibility = View.VISIBLE
                formatOptions.visibility = View.GONE
                resolutionOptions.visibility = View.VISIBLE
                rotateOptions.visibility = View.GONE
                actionButton.text = getString(R.string.compress)
            }
            Mode.CONVERT -> {
                compressOptions.visibility = View.GONE
                formatOptions.visibility = View.VISIBLE
                resolutionOptions.visibility = View.VISIBLE
                rotateOptions.visibility = View.GONE
                actionButton.text = "Convert"
            }
            Mode.MP3 -> {
                compressOptions.visibility = View.GONE
                formatOptions.visibility = View.GONE
                resolutionOptions.visibility = View.GONE
                rotateOptions.visibility = View.GONE
                actionButton.text = "Extract MP3"
            }
            Mode.ROTATE -> {
                compressOptions.visibility = View.GONE
                formatOptions.visibility = View.GONE
                resolutionOptions.visibility = View.GONE
                rotateOptions.visibility = View.VISIBLE
                actionButton.text = "Rotate"
            }
        }
    }

    private fun selectedResolution(): VideoCompressor.Resolution {
        return when (findViewById<RadioGroup>(R.id.rgResolution).checkedRadioButtonId) {
            R.id.rbRes720 -> VideoCompressor.Resolution.P720
            R.id.rbRes1080 -> VideoCompressor.Resolution.P1080
            else -> VideoCompressor.Resolution.ORIGINAL
        }
    }

    private fun selectedFormat(): VideoCompressor.OutputFormat {
        return when (findViewById<RadioGroup>(R.id.rgFormat).checkedRadioButtonId) {
            R.id.rbFmtWebm -> VideoCompressor.OutputFormat.WEBM
            R.id.rbFmtMov -> VideoCompressor.OutputFormat.MOV
            R.id.rbFmtMkv -> VideoCompressor.OutputFormat.MKV
            else -> VideoCompressor.OutputFormat.MP4
        }
    }

    private fun selectedCodec(): VideoCompressor.Codec {
        return when (findViewById<RadioGroup>(R.id.rgCodec).checkedRadioButtonId) {
            R.id.rbH265 -> VideoCompressor.Codec.H265
            R.id.rbAV1 -> VideoCompressor.Codec.AV1
            else -> VideoCompressor.Codec.H264
        }
    }

    private fun selectedRotateMode(): VideoCompressor.RotateMode {
        return when (findViewById<RadioGroup>(R.id.rgRotate).checkedRadioButtonId) {
            R.id.rbRotCcw -> VideoCompressor.RotateMode.CCW90
            R.id.rbRot180 -> VideoCompressor.RotateMode.ROT180
            R.id.rbRotFlipH -> VideoCompressor.RotateMode.FLIP_H
            R.id.rbRotFlipV -> VideoCompressor.RotateMode.FLIP_V
            else -> VideoCompressor.RotateMode.CW90
        }
    }

    private fun startAction() {
        val uri = inputUri ?: run {
            Toast.makeText(this, getString(R.string.pick_first_video), Toast.LENGTH_SHORT).show()
            return
        }
        val status = findViewById<TextView>(R.id.tvStatus)
        val result = findViewById<TextView>(R.id.tvResult)
        // Never crash on a phone where the native engine cannot load.
        if (!VideoCompressor.isEngineAvailable()) {
            status.text = "Video engine couldn't start on this phone. " +
                "Please restart the app and try again."
            return
        }
        try {
            when (mode) {
                Mode.COMPRESS -> startCompress(uri, status, result)
                Mode.CONVERT -> startConvert(uri, status, result)
                Mode.MP3 -> startMp3(uri, status, result)
                Mode.ROTATE -> startRotate(uri, status, result)
            }
        } catch (t: Throwable) {
            findViewById<LinearProgressIndicator>(R.id.progress).visibility = View.GONE
            status.text = "Failed: ${t.message ?: "couldn't start"}"
        }
    }

    private fun startCompress(uri: Uri, status: TextView, result: TextView) {
        val progress = findViewById<LinearProgressIndicator>(R.id.progress)
        val codec = selectedCodec()
        val resolution = selectedResolution()

        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.text = "Compressing… CRF $selectedCrf, ${codec.name}, ${resolution.label} resolution"
        result.text = ""

        // FFmpeg writes to a temp file in the app cache; the finished
        // file is then published to Movies/Femilaa via MediaStore
        // (scoped storage — direct writes to Movies fail on Android 10+).
        val out = File(cacheDir, "femilaa_crf${selectedCrf}_${System.currentTimeMillis()}.mp4")
        val inputFile = FileUtils.copyUriToCache(this, uri, "input_${System.currentTimeMillis()}.mp4")
        if (inputFile == null) {
            progress.visibility = View.GONE
            status.text = "Couldn't open this video — try again"
            return
        }

        // Best compression: the app tries the user's settings first,
        // and if the result isn't smaller it automatically escalates
        // to stronger settings (higher CRF, then 720p) until the
        // output IS smaller. It never hands back a bigger file.
        VideoCompressor.compressBest(
            inputFile.absolutePath, out.absolutePath, inputSize, selectedCrf, codec, resolution,
            onProgress = { percent -> runOnUiThread { progress.progress = percent } },
            onDone = { ok, note ->
                runOnUiThread {
                    progress.visibility = View.GONE
                    if (ok) {
                        val after = out.length()
                        val saved = MediaStoreSaver.save(
                            this, out, MediaStoreSaver.Kind.VIDEO, out.name
                        )
                        status.text = if (saved != null) "Done — saved to Movies/Femilaa$note"
                        else "Done, but couldn't save to Movies — please try again"
                        result.text = "${FileUtils.formatSize(inputSize)} → ${FileUtils.formatSize(after)} " +
                            "(${FileUtils.savedPercent(inputSize, after)})"
                    } else {
                        status.text = "Failed: $note"
                    }
                }
            }
        )
    }

    private fun startConvert(uri: Uri, status: TextView, result: TextView) {
        val progress = findViewById<LinearProgressIndicator>(R.id.progress)
        val format = selectedFormat()
        val resolution = selectedResolution()

        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.text = "Converting to ${format.label}… ${resolution.label} resolution"
        result.text = ""

        val out = File(cacheDir, "femilaa_convert_${System.currentTimeMillis()}.${format.extension}")
        val inputFile = FileUtils.copyUriToCache(this, uri, "input_${System.currentTimeMillis()}.mp4")
        if (inputFile == null) {
            progress.visibility = View.GONE
            status.text = "Couldn't open this video — try again"
            return
        }

        VideoCompressor.convert(
            inputFile.absolutePath, out.absolutePath, format, 28, resolution,
            onProgress = { percent -> runOnUiThread { progress.progress = percent } },
            onDone = { ok, message ->
                runOnUiThread {
                    progress.visibility = View.GONE
                    if (ok) {
                        val after = out.length()
                        val saved = MediaStoreSaver.save(
                            this, out, MediaStoreSaver.Kind.VIDEO, out.name, format.mime
                        )
                        status.text = if (saved != null) "Done — saved to Movies/Femilaa"
                        else "Done, but couldn't save to Movies — please try again"
                        result.text = "${FileUtils.formatSize(inputSize)} → ${FileUtils.formatSize(after)} " +
                            "(${format.label} format)"
                    } else {
                        status.text = "Failed: $message"
                    }
                }
            }
        )
    }

    private fun startMp3(uri: Uri, status: TextView, result: TextView) {
        val progress = findViewById<LinearProgressIndicator>(R.id.progress)

        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.text = "Extracting MP3 audio…"
        result.text = ""

        val out = File(cacheDir, "femilaa_audio_${System.currentTimeMillis()}.mp3")
        val inputFile = FileUtils.copyUriToCache(this, uri, "input_${System.currentTimeMillis()}.mp4")
        if (inputFile == null) {
            progress.visibility = View.GONE
            status.text = "Couldn't open this video — try again"
            return
        }

        VideoCompressor.extractMp3(
            inputFile.absolutePath, out.absolutePath,
            onProgress = { percent -> runOnUiThread { progress.progress = percent } },
            onDone = { ok, message ->
                runOnUiThread {
                    progress.visibility = View.GONE
                    if (ok) {
                        val after = out.length()
                        // MP3 is audio — save it to Music/Femilaa so it
                        // shows up in music players, not in Movies.
                        val saved = MediaStoreSaver.save(
                            this, out, MediaStoreSaver.Kind.AUDIO, out.name
                        )
                        status.text = if (saved != null) "Done — saved to Music/Femilaa"
                        else "Done, but couldn't save — please try again"
                        result.text = "Audio extracted: ${FileUtils.formatSize(after)} MP3"
                    } else {
                        status.text = "Failed: $message"
                    }
                }
            }
        )
    }

    private fun startRotate(uri: Uri, status: TextView, result: TextView) {
        val progress = findViewById<LinearProgressIndicator>(R.id.progress)
        val rotateMode = selectedRotateMode()

        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.text = "Rotating video… ${rotateMode.label}"
        result.text = ""

        val out = File(cacheDir, "femilaa_rotated_${System.currentTimeMillis()}.mp4")
        val inputFile = FileUtils.copyUriToCache(this, uri, "input_${System.currentTimeMillis()}.mp4")
        if (inputFile == null) {
            progress.visibility = View.GONE
            status.text = "Couldn't open this video — try again"
            return
        }

        VideoCompressor.rotate(
            inputFile.absolutePath, out.absolutePath, rotateMode,
            onProgress = { percent -> runOnUiThread { progress.progress = percent } },
            onDone = { ok, message ->
                runOnUiThread {
                    progress.visibility = View.GONE
                    if (ok) {
                        val after = out.length()
                        val saved = MediaStoreSaver.save(
                            this, out, MediaStoreSaver.Kind.VIDEO, out.name
                        )
                        status.text = if (saved != null) "Done — saved to Movies/Femilaa"
                        else "Done, but couldn't save to Movies — please try again"
                        result.text = "Rotated ${rotateMode.label}: ${FileUtils.formatSize(after)}"
                    } else {
                        status.text = "Failed: $message"
                    }
                }
            }
        )
    }

    override fun onDestroy() {
        VideoCompressor.cancel()
        super.onDestroy()
    }
}
