package com.hakunaa.app.video

import android.Manifest
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.content.ClipData
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.DragEvent
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.Presets
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.ui.EXTRA_OPEN_TOOL
import com.hakunaa.app.ui.EXTRA_SHOW_INTRO
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Video Tools menu (v0.1.159): single screen, NO scroll. 10 tools in
 * 2 cols x 5 rows, ALL the same size, lite pink cards (#FFF5F8) +
 * pink border, code-drawn PDF-theme icons (VideoIconView) + white glyphs.
 * Every tool: intro popup (name + bullets + Pick Video / Back) ->
 * pick video -> full-screen tool screen with ALL options inside.
 * Compress tools share one screen with Quick / Smart / Advanced
 * tabs (same picked video). VideoCompressor's algorithm is
 * untouched — this activity only calls it; new FFmpeg work lives
 * in VideoToolsEngine. PDF / Image / Scanner are untouched.
 */
class VideoToolsActivity : AppCompatActivity() {

    // Lightest pink (user-picked shade A, 2026-11-21 — same intensity
    // as the PDF menu's teal #E0F2F1) + pink border.
    private val pinkCard = 0xFFFFF5F8.toInt()
    private val pinkBorder = 0xFFF06292.toInt()
    private val pinkDark = 0xFFEC407A.toInt()

    private data class Tool(
        val name: String,
        val subtitle: String,
        val iconKind: VideoIconView.Kind,
        val explain: String,
        val action: () -> Unit
    )

    // Single-video picker, shared by every tool (one callback at a
    // time — each tool sets it right before launching).
    private var singleVideoCallback: ((Uri) -> Unit)? = null
    private val pickSingleVideo =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            pickerFlowActive = false
            if (uri != null) singleVideoCallback?.invoke(uri)
            singleVideoCallback = null
        }

    // Multi-video picker for Multi Compress (v0.1.217): the
    // system picker with multi-select. GetMultipleContents
    // returns a List<Uri> (empty when the user backs out).
    private var multiPickCallback: ((List<Uri>) -> Unit)? = null
    private val pickMultiVideos =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            pickerFlowActive = false
            val cb = multiPickCallback
            multiPickCallback = null
            if (uris.isNotEmpty()) cb?.invoke(uris)
        }

    // Gallery image picker for Custom Thumbnail (v0.1.198 Fix 7).
    private var singleImageCallback: ((Uri) -> Unit)? = null
    private val pickSingleImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            pickerFlowActive = false
            if (uri != null) singleImageCallback?.invoke(uri)
            singleImageCallback = null
        }

    // Full-screen tool overlay (one at a time).
    private var toolOverlay: View? = null
    private var overlayBitmaps = mutableListOf<Bitmap>()

    // Current picked video (shared across compress tabs).
    private var inputUri: Uri? = null
    private var inputFile: File? = null
    private var inputSize: Long = -1
    private var inputName: String = ""
    private var probeInfo: VideoToolsEngine.ProbeInfo? = null
    // v0.1.356 (H4): unsaved result files owned by this
    // screen — registered in-use so cleanExpired cannot
    // delete a DONE result before Save. Dropped on destroy
    // (normal Cache expiry then applies).
    private val protectedResults =
        java.util.Collections.synchronizedSet(mutableSetOf<File>())
    private fun protectResult(f: File): File {
        try {
            protectedResults.add(f)
            CacheManager.markInUse(f)
        } catch (_: Throwable) { }
        return f
    }

    // Compress state (shared across the 3 tabs).
    private var compressTab = 0 // 0 Quick, 1 Smart, 2 Advanced
    private var quickCrf = 28
    private var quickRes = VideoCompressor.Resolution.ORIGINAL
    private var quickCodec = VideoCompressor.Codec.H264
    private var advCrf = 28
    // v0.1.260 (audit H2): one-shot CRF override + tried flag for the
    // "Optimize" re-run when an Advanced encode comes out BIGGER than
    // the original. Optimize re-encodes once at CRF 38 (strongest);
    // if that is still bigger, no Optimize is offered again.
    private var advOptimizeCrf: Int? = null
    private var advOptimizeTried: Boolean = false
    private var advUseBitrate = false
    // v0.1.216 (user 2026-12-01 11:06 IST): bitrate is a Double
    // (Mbps), not Int — the user must be able to enter float
    // values like 0.1 Mbps (the original here is 0.23 Mbps, so
    // whole-number Mbps are useless). 8.0 is only the internal
    // fallback when the original bitrate is unknown; the popup
    // pre-fills the ORIGINAL bitrate (the Max) instead. The
    // encoder (VideoToolsEngine.AdvancedOptions.bitrateMbps) is
    // now Double too, and FFmpeg accepts decimal bitrates
    // ("0.23M", "0.1M").
    private var advBitrateMbps = 8.0
    // v0.1.213 (user 2026-12-01 07:11 IST): the Bitrate card showed
    // "8 Mbps" by default, which is confusing — the user never
    // entered 8. The card now shows "- Mbps" until the user actually
    // enters a bitrate in the Bitrate popup; then it shows the
    // entered value. advBitrateMbps = 8.0 stays the internal fallback
    // for the encode; only the DISPLAY changes.
    private var advBitrateEntered = false
    private var advRes = VideoCompressor.Resolution.ORIGINAL
    private var advFps = 0 // 0 = original
    private var advCodec = VideoCompressor.Codec.H264
    private var advAudioKeep = true
    private var advAudioBitrate = "128k"
    // v0.1.204 Advanced redesign: audio format (aac / opus) and
    // audio channels (2 = stereo, 1 = mono).
    private var advAudioFormat = "aac"
    private var advAudioChannels = 2
    private var advTwoPass = false
    private var advFormat = "mp4"
    private var advPreset = "medium"
    private var advDenoise = false
    private var advSharpen = false
    private var smartResults = mutableListOf<SmartResult>()

    // --------------------------------------------------------------
    // Multi Compress state (v0.1.217, user Build 2026-12-01 14:04
    // IST "Build your best"). Plan:
    // ~/workspace/multi-compress-plan-2026-12-01.md (v2).
    // Reuses VideoCompressor.compressBest — Quick's function, the
    // ladder (user CRF -> 33 -> 38, stops at the first rung that
    // saves >=10%). v0.1.219 (user 2026-12-01 16:38 IST): "Quick
    // la ena function oo adha apdiyae inga pananum avlo than..
    // Based on Vidoe and options." Smart picks ONE CRF from the
    // video's bitrate (multiSmartCrf) and runs once — no 3-encode
    // Smart. VideoCompressor.kt UNTOUCHED. Never auto-saves: Save
    // only on a row Save button or Save All.
    // --------------------------------------------------------------
    private enum class MultiStatus { WAITING, COMPRESSING, DONE, FAILED, CANCELLED }

    private data class MultiItem(
        val sourceUri: Uri,
        val file: File, // cached copy of the picked video
        val name: String,
        val size: Long,
        var durationMs: Long = 0L,
        var width: Int = 0,
        var height: Int = 0,
        var quality: String? = null, // null = use global
        var resolution: VideoCompressor.Resolution? = null, // null = use global
        var codec: VideoCompressor.Codec? = null, // null = use global
        var status: MultiStatus = MultiStatus.WAITING,
        var progress: Int = 0,
        var overallFrac: Float = 0f, // v0.1.224: pct/100 for the current video (one encode, no ladder)
        var outFile: File? = null,
        var outSize: Long = -1L,
        var effectiveCrf: Int = 0, // V-M4: the CRF this item really encoded at (max of quality + Smart CRF)
        var saving: Boolean = false, // V-H2: a Save tap for this row is already running
        var alreadyOptimized: Boolean = false,
        var failReason: String = "",
        var saved: Boolean = false,
        var removed: Boolean = false,
        var thumb: Bitmap? = null,
        var thumbFailed: Boolean = false, // v0.1.225: thumbnail could not be made — skip it (never retry forever)
        var rowViews: MultiRowViews? = null
    )

    /** Live view refs for one Multi row, so progress updates touch
     *  ONLY that row's button + status (never a full list rebuild
     *  at 30fps). Set when the row is built, cleared on rebuild. */
    private class MultiRowViews(
        val row: LinearLayout,
        val thumbView: ImageView,
        val playBadge: TextView,
        val nameText: TextView,
        val metaText: TextView,
        val statusText: TextView,
        val sideButton: FrameLayout,
        val buttonFill: View,
        val buttonLabel: TextView,
        val fillBg: GradientDrawable,
        val buttonBg: GradientDrawable,
        val removeBtn: TextView
    )

    private var multiItems = mutableListOf<MultiItem>()
    private var multiQuality = "Balanced" // global default (Quick default)
    private var multiRes = VideoCompressor.Resolution.ORIGINAL // global
    private var multiCodec = VideoCompressor.Codec.H264 // global
    // v0.1.220 (user 2026-12-01 17:27 IST): "ila ta option screen
    // la preset speed um veikalam" — a SPEED option on the Options
    // screen (global, like Quality/Resolution). Multi was "very very
    // worst" slow (59-sec video = 5 min on the "medium" preset).
    // v0.1.222: redesigned to 4 options (Ultra Fast, Fast, Balance,
    // Ultra Slow) — see multiPresetFfmpeg below. Multi ONLY —
    // Quick, Advanced, Convert and WhatsApp never pass a preset, so
    // they are untouched.
    private var multiPreset = "Balance" // global SPEED default (user 2026-12-01 20:00 IST: "Default aa Balance la irukanum")
    /** FFmpeg preset string for the SPEED option (never "" now —
     *  every option passes a -preset flag). */
    // v0.1.222 (user 2026-12-01 19:58 IST): SPEED redesigned to
    // 4 options — Ultra Fast, Fast, Balance, Ultra Slow. Balance
    // ("fast" preset) is the default: faster than the old
    // "medium", still good quality. Ultra Slow ("veryslow") is
    // the new slowest/best-compression option.
    private fun multiPresetFfmpeg(): String = when (multiPreset) {
        "Ultra Fast" -> "ultrafast"
        "Fast" -> "veryfast"
        "Balance" -> "fast"
        "Ultra Slow" -> "veryslow"
        else -> "fast" // "Balance" (default)
    }
    private var multiWorkerAlive = false
    private var multiCancelled = false
    private var multiRoot: View? = null // overlay root of the Compress screen
    // Serialises ALL FFmpeg work (encode vs thumbnail) so a
    // thumbnail extraction never runs during a compress. A
    // ReentrantLock (not synchronized) so the thumbnail thread
    // can tryLock with a timeout instead of blocking for minutes.
    private val multiEngineLock = java.util.concurrent.locks.ReentrantLock()
    private val multiMaxBatch = 20

    private var smartSelected = -1
    private var smartRunning = false
    // Smart priority (v0.1.201): what matters most to the user —
    // 0 = Best Quality, 1 = Balanced (default), 2 = Smallest Size.
    // Sets which of the 3 Smart results is selected by default.
    private var smartPriority = 1
    // v0.1.198 Fix 5: the bottom "Save selected" button of the
    // fixed Smart screen (created in showSmartScreen, shown by
    // showSmartResults once results exist).
    private var smartSaveBtn: TextView? = null
    private var smartAnalyzeBtn: TextView? = null

    // Video to Audio result preview player (v0.1.199): a plain
    // ExoPlayer (audio only) — released in dismissToolOverlay /
    // onDestroy so it never keeps playing after the screen closes.
    private var audioResultPlayer: ExoPlayer? = null
    private var audioResultHandler: Handler? = null
    private var audioResultTick: Runnable? = null

    // Rotate v2 state (v0.1.199): free angle 0-360, flips, zoom
    // 1-2, pan in preview px. Default angle 90 = old CW90.
    // v0.1.200 rework: base = accumulated 90-degree steps (0-359),
    // fine = -45..45 slider. Total angle = base + fine. Zoom/pan
    // removed (were the confusing part) — rotateFree now runs at
    // default zoom 1.0 with no pan.
    private var rotateBase90 = 0
    private var rotateFine = 0f
    private var rotateFlipH = false
    private var rotateFlipV = false
    private var rotatePreviewView: ExoVideoView? = null

    private data class SmartResult(
        val label: String,
        val file: File,
        val size: Long,
        val savedPct: Int,
        val isBest: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_tools)

        // Status bar (v0.1.97): keep it visible, no overlap.
        // Must be called AFTER setContentView (v0.1.133).
        StatusBar.setup(this, true)
        val toolbar =
            findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        // Dark Mode header (colour only): title + back arrow follow
        // the night-aware text colour, bar follows the surface —
        // never a dark title/arrow on the dark header.
        toolbar.setBackgroundColor(getColor(R.color.femilaa_surface))
        toolbar.setTitleTextColor(getColor(R.color.femilaa_text))
        toolbar.navigationIcon?.mutate()
            ?.setTint(AppTheme.tint(getColor(R.color.femilaa_text)))

        buildMenu()

        // Direct open from Main UI Quick pick / Favorites / search
        // (navigation routing only): show the SAME intro popup the
        // menu card opens first (icon + bullets + Back / Pick
        // Video) — never the picker directly (user 2026-12-14).
        // Back from the intro finishes this activity, returning to
        // Main; Pick runs the tool's normal entry (defaults reset
        // + picker + tool screen). Without the intro flag the
        // entry runs straight away, as before. Skipped on
        // rotation so a recreated activity never reopens it.
        if (savedInstanceState == null) {
            val openId = intent.getStringExtra(EXTRA_OPEN_TOOL)
            val introTool = if (
                intent.getBooleanExtra(EXTRA_SHOW_INTRO, false)
            ) {
                val introName = mapOf(
                    "compress_video" to "Quick Compress",
                    "video_smart" to "Smart Compress",
                    "video_multi" to "Multi Compress",
                    "video_advanced" to "Advanced Compress",
                    "video_convert" to "Convert",
                    "video_rotate" to "Rotate",
                    "video_audio" to "Video to Audio",
                    "video_cutter" to "Video Cutter",
                    "video_thumb" to "Custom Thumbnail",
                    "video_crop" to "Video Crop"
                )[openId]
                menuTools.firstOrNull { it.name == introName }
            } else null
            if (introTool != null) {
                showToolPopup(introTool, finishOnBack = true)
            } else when (openId) {
                "compress_video" -> {
                    resetQuickDefaults()
                    pickVideoThen { showCompressScreen(0) }
                }
                "video_smart" -> {
                    resetSmartDefaults()
                    pickVideoThen { showCompressScreen(1) }
                }
                "video_multi" -> {
                    recycleAllMultiThumbs()
                    synchronized(multiItems) { multiItems.clear() }
                    resetMultiDefaults()
                    pickMultiThen { showMultiListScreen() }
                }
                "video_advanced" -> {
                    resetAdvancedDefaults()
                    pickVideoThen { showCompressScreen(2) }
                }
                "video_convert" -> {
                    resetConvertDefaults()
                    pickVideoThen { showConvertScreen() }
                }
                "video_rotate" -> {
                    resetRotateDefaults()
                    pickVideoThen { showRotateScreen() }
                }
                "video_audio" -> {
                    resetAudioDefaults()
                    pickVideoThen { showAudioScreen() }
                }
                "video_cutter" -> pickVideoThen { showCutterScreen() }
                "video_thumb" -> {
                    resetThumbDefaults()
                    pickVideoThen { showThumbnailScreen() }
                }
                "video_crop" -> {
                    resetCropDefaults()
                    pickVideoThen { showCropScreen() }
                }
            }
        }

        // System Back inside a video tool asks "Leave?" first
        // (PDF pattern, v0.1.155), instead of dropping straight
        // back to the menu.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullScreenRoot != null) {
                    closeFullScreenPlayer()
                } else if (toolOverlay != null) {
                    attemptLeaveVideo { dismissToolOverlay() }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** Plain TextView pill button (PDF pattern, v0.1.151): a plain
     * TextView + GradientDrawable, never a MaterialButton (whose
     * text clipped to nothing in the v0.1.150 tool popup). */
    private fun popupPillButton(text: String, filled: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                if (filled) {
                    setColor(AppTheme.bg(pinkDark))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(pinkDark))
                }
            }
            setTextColor(if (filled) AppTheme.text(Color.WHITE) else AppTheme.text(pinkDark))
            setOnClickListener { onClick() }
        }
    }

    /** Stateful chip for exclusive choices (PDF Resize lesson:
     * Material3 radios render ALL selected on the user's phone —
     * use chips). Selected = pink fill + white text; unselected =
     * white fill + grey border + dark text. */
    private fun chip(text: String, selected: Boolean, onClick: () -> Unit): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        setChipSelected(tv, selected)
        tv.setOnClickListener { onClick() }
        return tv
    }

    private fun setChipSelected(tv: TextView, selected: Boolean) {
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20).toFloat()
            if (selected) {
                setColor(AppTheme.bg(pinkDark))
            } else {
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
        }
        tv.setTextColor(if (selected) AppTheme.text(Color.WHITE) else getColor(R.color.femilaa_text))
    }

    /** A chip group that wraps into several rows (max 5 chips per
     *  row) and keeps exactly one chip selected across ALL rows.
     *  Used by resolutionChips — 9 resolutions do not fit one row. */
    private fun chipRows(
        options: List<String>,
        selectedIdx: Int,
        onSelect: (Int) -> Unit
    ): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val chips = mutableListOf<TextView>()
        for (rowStart in options.indices step 4) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (rowStart > 0) topMargin = dp(8) }
            }
            for (i in rowStart until minOf(rowStart + 4, options.size)) {
                val c = chip(options[i], i == selectedIdx) {
                    for ((j, cc) in chips.withIndex()) setChipSelected(cc, j == i)
                    onSelect(i)
                }
                c.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                chips.add(c)
                row.addView(c)
            }
            box.addView(row)
        }
        return box
    }

    /** A chip row that keeps exactly one chip selected. */
    private fun chipRow(
        options: List<String>,
        selectedIdx: Int,
        onSelect: (Int) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val chips = mutableListOf<TextView>()
        for ((i, opt) in options.withIndex()) {
            val c = chip(opt, i == selectedIdx) {
                for ((j, cc) in chips.withIndex()) setChipSelected(cc, j == i)
                onSelect(i)
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            c.layoutParams = lp
            chips.add(c)
            row.addView(c)
        }
        return row
    }

    private fun sectionLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
    }

    /** Full-width pink filled action button (56dp). */
    private fun actionButton(text: String, onClick: () -> Unit): TextView {
        return popupPillButton(text, true, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(20) }
        }
    }

    /** Flexible empty space: absorbs leftover height on tall
     *  screens (collapses to 0 on short ones), so fixed screens
     *  distribute their content instead of leaving one dead gap
     *  at the bottom. Layout only — no visible element. */
    private fun flexSpacer(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        )
    }

    /** Selectable option row (name + detail, tap to select).
     * Selected = pink tint + pink border + check mark. */
    private fun optionRow(
        title: String,
        detail: String,
        selected: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            // v0.1.215 (user 2026-12-01 08:15 IST, screenshot
            // 37407_28_hzkx.jpg): "En mela Boxes size romba small
            // pana medium a perfect a irukanum high medium low
            // buttons lam." The v0.1.214 padding cut (12dp -> 8dp)
            // made the QUALITY boxes TOO SMALL and left empty
            // space at the bottom. Now 10dp vertical — MEDIUM
            // (between the original 12dp and the too-small 8dp),
            // perfect size, and the content fills the screen
            // better so the bottom gap shrinks. optionRow is used
            // by Quick's QUALITY rows AND (v0.1.218) by Multi's
            // Options QUALITY boxes, so this touches both.
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        setOptionRowSelected(row, selected)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val t = TextView(this).apply {
            text = title
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val d = TextView(this).apply {
            text = detail
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        texts.addView(t)
        texts.addView(d)
        val check = TextView(this).apply {
            text = if (selected) "✓" else ""
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
        }
        row.addView(texts)
        row.addView(check)
        row.setOnClickListener { onClick() }
        row.tag = check
        return row
    }

    private fun setOptionRowSelected(row: LinearLayout, selected: Boolean) {
        row.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            if (selected) {
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            } else {
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
        }
        (row.tag as? TextView)?.text = if (selected) "✓" else ""
    }

    /** Slider row: label + value + SeekBar. */
    private fun sliderRow(
        label: String,
        max: Int,
        progress: Int,
        formatValue: (Int) -> String,
        onChange: (Int) -> Unit
    ): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val lab = TextView(this).apply {
            text = label
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valView = TextView(this).apply {
            text = formatValue(progress)
            textSize = 14f
            setTextColor(AppTheme.text(pinkDark))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        top.addView(lab)
        top.addView(valView)
        val seek = SeekBar(this).apply {
            this.max = max
            this.progress = progress
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                valView.text = formatValue(p)
                onChange(p)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        wrap.addView(top)
        wrap.addView(seek)
        return wrap
    }

    /** Rounded white input box (PDF pattern, v0.1.151). */
    private fun inputBoxBackground(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(AppTheme.bg(Color.WHITE))
            setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
        }
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return ""
        val s = (ms / 1000).toInt()
        val m = s / 60
        val sec = s % 60
        return "%d:%02d".format(m, sec)
    }

    private fun formatClock(ms: Long): String {
        val s = (ms / 1000).toInt()
        val m = s / 60
        val sec = s % 60
        return "%02d:%02d".format(m, sec)
    }

    /** Format a bitrate in Mbps for display (v0.1.216): whole
     *  numbers show without a decimal ("8"), fractions show up
     *  to 2 decimals with trailing zeros trimmed ("0.23",
     *  "0.1"). Locale.US so the decimal separator is always ".",
     *  never a comma. */
    private fun formatMbps(v: Double): String {
        if (v % 1.0 == 0.0) return v.toInt().toString()
        return String.format(java.util.Locale.US, "%.2f", v)
            .trimEnd('0').trimEnd('.')
    }

    // ------------------------------------------------------------------
    // Menu — 10 tools, 2 cols x 5 rows, ALL the same size, single
    // screen NO scroll (user correction, 2026-11-21). Lite pink
    // cards + pink border, premium gradient-square vector icons.
    // ------------------------------------------------------------------

    // v0.1.244 (user 2026-12-02 18:43 IST): tool settings reset to
    // defaults on MENU entry. The user noticed that changing a
    // setting (e.g. Advanced preset Medium -> Slow), leaving, and
    // re-entering kept the changed value instead of the default —
    // in ALL tools. Same pattern as Multi (v0.1.218, which clears
    // the queue in the menu onClick): reset in the menu onClick,
    // BEFORE pickVideoThen. In-flow Back from a result screen calls
    // the show function directly, so going back inside the flow
    // keeps the settings (for adjustment + re-compress). Cutter
    // needs no reset here — showCutterScreen already sets
    // cutStartMs = 0 / cutEndMs = duration on entry.
    private fun resetQuickDefaults() {
        quickCrf = 28
        quickRes = VideoCompressor.Resolution.ORIGINAL
        quickCodec = VideoCompressor.Codec.H264
    }
    private fun resetSmartDefaults() { smartPriority = 1 }
    private fun resetAdvancedDefaults() {
        advCrf = 28
        advUseBitrate = false
        advBitrateMbps = 8.0
        advBitrateEntered = false
        advRes = VideoCompressor.Resolution.ORIGINAL
        advFps = 0
        advCodec = VideoCompressor.Codec.H264
        advAudioKeep = true
        advAudioBitrate = "128k"
        advAudioFormat = "aac"
        advAudioChannels = 2
        advTwoPass = false
        advFormat = "mp4"
        advPreset = "medium"
        advDenoise = false
        advSharpen = false
    }
    private fun resetMultiDefaults() {
        multiQuality = "Balanced"
        multiRes = VideoCompressor.Resolution.ORIGINAL
        multiCodec = VideoCompressor.Codec.H264
        multiPreset = "Balance"
    }
    private fun resetConvertDefaults() { convertFormat = VideoToolsEngine.ConvertFormat.MP4 }
    private fun resetRotateDefaults() {
        rotateBase90 = 0
        rotateFine = 0f
        rotateFlipH = false
        rotateFlipV = false
    }
    private fun resetAudioDefaults() { audioFormat = VideoToolsEngine.AudioFormat.MP3 }
    private fun resetThumbDefaults() {
        thumbFrameFile = null
        thumbFrameMs = 1000L
    }
    private fun resetCropDefaults() {
        cropPresetIdx = 0
        cropRect = intArrayOf(0, 0, 0, 0)
    }

    /** Every menu tool, kept so direct routing can show the
     *  tapped tool's existing intro popup (Favorites / Quick
     *  pick / search) without duplicating its definition. */
    private var menuTools: List<Tool> = emptyList()

    private fun buildMenu() {
        val area = findViewById<LinearLayout>(R.id.contentArea)
        val tools = listOf(
            Tool("Quick Compress", "Pick quality", VideoIconView.Kind.QUICK,
                "• Pick a video, pick a quality\n• High / Balanced / Low / Lowest\n• Smaller file, same look") {
                resetQuickDefaults()
                pickVideoThen { showCompressScreen(0) }
            },
            Tool("Smart Compress", "Auto best size", VideoIconView.Kind.SMART,
                "• Automatic — best size for your video\n• Up to 4 results at one time\n• Real sizes, pick the best one") {
                resetSmartDefaults()
                pickVideoThen { showCompressScreen(1) }
            },
            // v0.1.195: Multi Compress (UI only — functions come
            // later, user 2026-11-26). Card shows in the menu at
            // position 3; tapping it says coming soon for now.
            // v0.1.217: Multi Compress is FULLY built now
            // (batch 20, one-by-one, ETA, per-video options,
            // fill-progress Save button, Save All duplicate
            // detection). v0.1.218: tapping it ALWAYS starts fresh
            // (clears the old queue + opens the multi-picker) —
            // user 2026-12-01 14:44 IST, screenshot 37438_1_ksm6.jpg:
            // "Major bug.. Once Velila poitu again Multi ku
            // vanthalu old pick apdiyae irku." Re-entering used to
            // RESUME the old picks; the user expects a fresh pick
            // every time. (In-flow Back from the Options screen
            // still calls showMultiListScreen() directly, so going
            // back inside the flow keeps the list.)
            Tool("Multi Compress", "Compress many at once", VideoIconView.Kind.MULTI,
                "• Pick many videos at once\n• One quality for all of them\n• Compress all, save all") {
                // Recycle the old queue's thumbnails before the
                // queue is dropped (bitmaps are never reused).
                recycleAllMultiThumbs()
                synchronized(multiItems) { multiItems.clear() }
                resetMultiDefaults()
                pickMultiThen { showMultiListScreen() }
            },
            Tool("Advanced Compress", "Full manual control", VideoIconView.Kind.ADVANCED,
                "• CRF slider or exact bitrate\n• Two-pass, preset, denoise, sharpen\n• Every setting in one place") {
                resetAdvancedDefaults()
                pickVideoThen { showCompressScreen(2) }
            },
            Tool("Convert", "12 formats", VideoIconView.Kind.CONVERT,
                "• MP4, MKV, MOV, WebM, AVI, WMV\n• FLV, MPG, 3GP, M4V, TS, GIF") {
                resetConvertDefaults()
                pickVideoThen { showConvertScreen() }
            },
            Tool("Rotate", "Rotate video", VideoIconView.Kind.ROTATE,
                "• 90° clockwise or counter-clockwise\n• 180°, flip horizontal / vertical\n• Audio stays untouched") {
                resetRotateDefaults()
                pickVideoThen { showRotateScreen() }
            },
            Tool("Video to Audio", "Video to MP3", VideoIconView.Kind.AUDIO,
                "• Pull the audio out of a video\n• MP3, M4A, WAV, OGG, FLAC\n• Saved to Music/Femilaa") {
                resetAudioDefaults()
                pickVideoThen { showAudioScreen() }
            },
            Tool("Video Cutter", "Cut a clip", VideoIconView.Kind.CUTTER,
                "• Cut a clip out of your video\n• Fast — no re-encode") {
                pickVideoThen { showCutterScreen() }
            },
            Tool("Custom Thumbnail", "Set video cover", VideoIconView.Kind.THUMB,
                "• Pick any frame of your video\n• Set it as the video cover\n• Shows in your gallery") {
                resetThumbDefaults()
                pickVideoThen { showThumbnailScreen() }
            },
            Tool("Video Crop", "Crop frame", VideoIconView.Kind.CROP,
                "• Crop the video frame\n• 16:9, 1:1, 9:16, 4:3\n• Centered, keeps the audio") {
                resetCropDefaults()
                pickVideoThen { showCropScreen() }
            }
        )
        menuTools = tools
        for (r in 0 until 5) {
            val rowTools = tools.subList(r * 2, r * 2 + 2)
            area.addView(buildRow(rowTools))
        }
    }

    private fun buildRow(tools: List<Tool>): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        for (tool in tools) row.addView(buildCard(tool))
        return row
    }

    private fun buildCard(tool: Tool): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            // Ripple: resolve the attribute id via the theme
            // (android.R.attr.* are attribute ids, never drawables).
            val outValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            foreground = getDrawable(outValue.resourceId)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * resources.displayMetrics.density
                setColor(AppTheme.bg(pinkCard))
                setStroke((2 * resources.displayMetrics.density).toInt(), AppTheme.border(pinkBorder))
            }
            val params = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
            )
            val m = dp(6)
            params.setMargins(m, m, m, m)
            layoutParams = params
            setPadding(dp(6), dp(6), dp(6), dp(6))
            // Tapping a tool opens its intro popup first
            // (explanation + Pick Video + Back) — never the file
            // picker directly (PDF pattern, v0.1.150).
            setOnClickListener { showToolPopup(tool) }
        }
        val icon = VideoIconView(this).apply {
            kind = tool.iconKind
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        card.addView(icon)
        val name = AppCompatTextView(this).apply {
            text = tool.name
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 11, 14, 1, TypedValue.COMPLEX_UNIT_SP
            )
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(name)
        val sub = TextView(this).apply {
            text = tool.subtitle
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        card.addView(sub)
        return card
    }

    // ------------------------------------------------------------------
    // Tool intro popup (PDF pattern, v0.1.150): tapping a tool opens
    // this popup FIRST — never the file picker directly. Icon in a
    // pink-tinted circle, short bullets, Pick Video / Back pills.
    // ------------------------------------------------------------------

    private fun showToolPopup(tool: Tool, finishOnBack: Boolean = false) {
        val dialog = AppTheme.dialog(this)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val iconWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(pinkCard))
            }
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        val icon = VideoIconView(this).apply {
            kind = tool.iconKind
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        iconWrap.addView(icon)
        card.addView(iconWrap)
        val title = TextView(this).apply {
            text = tool.name
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        card.addView(title)
        val explain = TextView(this).apply {
            text = tool.explain
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
            }
        }
        card.addView(explain)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(24) }
        }
        val btnBack = popupPillButton("Back", false) {
            dialog.dismiss()
            // Direct routing (Favorites / Quick pick / search):
            // Back returns to Main, not to this category menu.
            if (finishOnBack) finish()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnPick = popupPillButton("Pick Video", true) {
            dialog.dismiss()
            tool.action()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        btnRow.addView(btnBack)
        btnRow.addView(btnPick)
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // Force the window to full width (PDF Fix #1 root cause:
        // a WRAP_CONTENT dialog measures the card collapsed).
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (finishOnBack) {
            // System Back / outside tap on the intro also returns
            // to Main. Pick dismisses (not cancels), so it never
            // finishes the activity.
            dialog.setOnCancelListener { finish() }
        }
        dialog.show()
    }

    // ------------------------------------------------------------------
    // Generic full-screen tool overlay (PDF pattern, v0.1.153).
    // Every tool screen is built on newToolOverlay(): a full-screen
    // root above the menu (status-bar padding, consumes ALL touches
    // so nothing falls through to the menu behind), a header with
    // X + title, and a ScrollView content area.
    // ------------------------------------------------------------------

    private fun newToolOverlay(title: String, topExtraDp: Int = 16, fillViewport: Boolean = false): LinearLayout {
        dismissToolOverlay()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppTheme.page(Color.WHITE))
            setPadding(dp(16), statusBarHeightPx() + dp(topExtraDp), dp(16), dp(16))
            // 2026-12-07: bottom bar above the nav bar
            // (3-button nav is tall — see StatusBar doc).
            StatusBar.applyNavigationBarBottomPadding(this, dp(16))
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeaveVideo { dismissToolOverlay() } }
        }
        val titleView = TextView(this).apply {
            text = title
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(titleView)
        root.addView(header)
        val scroll = ScrollView(this).apply {
            // v0.1.207: fillViewport stretches short content to the
            // viewport so a weight-1 spacer can pin the action
            // button to the bottom (Advanced). Default false.
            isFillViewport = fillViewport
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(content)
        root.addView(scroll)
        findViewById<ViewGroup>(android.R.id.content).addView(root)
        toolOverlay = root
        return content
    }

    /** Fixed (non-scrolling) tool overlay — v0.1.198 Fix 5
     * (Smart Compress redesign). SAME root + header as
     * newToolOverlay, but the content is NOT inside a ScrollView:
     * the content LinearLayout takes weight 1, so the screen is a
     * fixed layout (header + fixed content) that cannot scroll.
     * Registered the same way (toolOverlay field, added to
     * android.R.id.content), so dismissToolOverlay clears it. */
    private fun newFixedToolOverlay(title: String, topExtraDp: Int = 16): LinearLayout {
        dismissToolOverlay()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppTheme.page(Color.WHITE))
            setPadding(dp(16), statusBarHeightPx() + dp(topExtraDp), dp(16), dp(16))
            // 2026-12-07: bottom bar above the nav bar
            // (3-button nav is tall — see StatusBar doc).
            StatusBar.applyNavigationBarBottomPadding(this, dp(16))
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding(dp(4), dp(4), dp(16), dp(4))
            setOnClickListener { attemptLeaveVideo { dismissToolOverlay() } }
        }
        val titleView = TextView(this).apply {
            text = title
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(close)
        header.addView(titleView)
        root.addView(header)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(content)
        findViewById<ViewGroup>(android.R.id.content).addView(root)
        toolOverlay = root
        return content
    }

    private fun dismissToolOverlay() {
        // v0.1.270 (C1): leaving a tool stops its encode — the
        // encode used to keep running invisibly, its notification
        // stayed, and on finish the result screen popped back over
        // the menu (Crop even SAVED a discarded crop). Cancel both
        // engines + hide the single notification, and bump the run
        // generation so a just-finished encode's queued onDone
        // cannot show a result or save (token checks in every
        // run* — Quick / Smart / Advanced / Convert / Rotate /
        // Audio / Cut / Crop / Capture / Attach, 2026-12-06 audit).
        // Safe on success paths too: newToolOverlay calls this when
        // a result screen opens, but by then the encode is done,
        // so cancel is a no-op on a finished session and the
        // notification was already hidden. v0.1.356: scoped to
        // the Single owner — Multi is truly unaffected now; its
        // worker loop breaks when toolOverlay changes and its
        // own leave-cancel stops its encode on the next progress
        // tick (the item goes back to WAITING, multiProcessItem).
        singleRunGeneration++
        singleRunActive = false
        try { VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
        try { VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
        hideSingleCompressNotification()
        closeFullScreenPlayer()
        val overlay = toolOverlay ?: return
        try {
            findViewById<ViewGroup>(android.R.id.content).removeView(overlay)
        } catch (_: Throwable) {
        }
        toolOverlay = null
        // Stop any playing preview video — a detached ExoVideoView
        // keeps its audio playing otherwise.
        for (vv in activeVideoViews) {
            try {
                vv.stopPlayback()
            } catch (_: Throwable) {
            }
        }
        activeVideoViews = mutableListOf()
        smartPreviewView = null
        rotatePreviewView = null
        releaseAudioResultPlayer()
        for (bmp in overlayBitmaps) {
            try {
                bmp.recycle()
            } catch (_: Throwable) {
            }
        }
        overlayBitmaps = mutableListOf()
    }

    /** Stop + release the Audio result preview player (v0.1.199).
     * Safe to call more than once; called from
     * dismissToolOverlay (Back / X / new overlay) and onDestroy. */
    private fun releaseAudioResultPlayer() {
        try {
            audioResultTick?.let { audioResultHandler?.removeCallbacks(it) }
        } catch (_: Throwable) {
        }
        audioResultTick = null
        audioResultHandler = null
        try {
            audioResultPlayer?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioResultPlayer?.release()
        } catch (_: Throwable) {
        }
        audioResultPlayer = null
    }

    /** Full-screen in-app video player (user 2026-11-24): every
     * Play / preview in Video Tools opens this professional
     * full-screen player — video fills the screen, X closes,
     * bottom bar has Play/Pause + SeekBar + time. Auto-plays on
     * open. Tap the video toggles play / pause. Back closes the
     * player first (no leave dialog). */
    private fun showFullScreenPlayer(uri: Uri) {
        closeFullScreenPlayer()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val player = ExoVideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(player)
        // Bottom control bar (semi-transparent black).
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(dp(12), dp(8), dp(12), dp(10))
            // 2026-12-07: seek/play row above the nav bar
            // (3-button nav — see StatusBar doc); the video
            // itself stays edge-to-edge.
            StatusBar.applyNavigationBarBottomPadding(this, dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM }
        }
        val seek = SeekBar(this).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        val playPause = TextView(this).apply {
            text = "❚❚"
            textSize = 22f
            setTextColor(AppTheme.text(Color.WHITE))
            setPadding(dp(8), dp(4), dp(16), dp(4))
        }
        val time = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 14f
            setTextColor(AppTheme.text(Color.WHITE))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottomRow.addView(playPause)
        bottomRow.addView(time)
        controls.addView(seek)
        controls.addView(bottomRow)
        root.addView(controls)
        // Top close button.
        val close = TextView(this).apply {
            text = "✕"
            textSize = 26f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(Color.WHITE))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = statusBarHeightPx()
            }
            setOnClickListener { closeFullScreenPlayer() }
        }
        root.addView(close)
        // Play / pause toggle (button + tap on the video).
        val togglePlay: () -> Unit = {
            try {
                if (player.isPlaying()) player.pause() else player.start()
            } catch (_: Throwable) {
            }
        }
        playPause.setOnClickListener { togglePlay() }
        player.setOnClickListener { togglePlay() }
        root.setOnClickListener { togglePlay() }
        // Seek bar: drag to seek; live update while playing.
        var userSeeking = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    val d = player.duration
                    if (d > 0) {
                        try {
                            player.seekTo((p * d / 1000).toInt())
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            override fun onStartTrackingTouch(s: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(s: SeekBar?) {
                userSeeking = false
            }
        })
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (fullScreenPlayer !== player) return
                try {
                    val d = player.duration
                    val pos = player.currentPosition.toLong()
                    if (d > 0 && !userSeeking) {
                        seek.progress = ((pos * 1000) / d).toInt().coerceIn(0, 1000)
                    }
                    time.text = "${formatClock(pos)} / ${formatClock(d)}"
                    playPause.text = if (player.isPlaying()) "❚❚" else "▶"
                } catch (_: Throwable) {
                }
                handler.postDelayed(this, 500)
            }
        }
        fullScreenHandler = handler
        fullScreenTick = tick
        fullScreenRoot = root
        fullScreenPlayer = player
        findViewById<ViewGroup>(android.R.id.content).addView(root)
        player.onError = { toast("Couldn't play this video") }
        player.setVideoURI(uri)
        player.start()
        handler.post(tick)
    }

    private fun closeFullScreenPlayer() {
        val root = fullScreenRoot ?: return
        fullScreenTick?.let { fullScreenHandler?.removeCallbacks(it) }
        fullScreenTick = null
        fullScreenHandler = null
        try {
            fullScreenPlayer?.stopPlayback()
        } catch (_: Throwable) {
        }
        fullScreenPlayer = null
        try {
            findViewById<ViewGroup>(android.R.id.content).removeView(root)
        } catch (_: Throwable) {
        }
        fullScreenRoot = null
    }

    /** Leave confirmation (PDF pattern, v0.1.155): "!" in a pink
     * circle, "Your work will be discarded.", Cancel (outline) /
     * Leave (filled). Shown on system Back OR a tool screen's X.
     * Done buttons and save-success paths do NOT ask. */
    private fun attemptLeaveVideo(onLeave: () -> Unit) {
        val dialog = AppTheme.dialog(this)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(20), dp(20), dp(20), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = TextView(this).apply {
            text = "!"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(pinkCard))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        val title = TextView(this).apply {
            text = "Leave this tool?"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) }
        }
        headerRow.addView(icon)
        headerRow.addView(title)
        card.addView(headerRow)
        val msg = TextView(this).apply {
            text = "Your work will be discarded."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        card.addView(msg)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        val btnCancel = popupPillButton("Cancel", false) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnLeave = popupPillButton("Leave", true) {
            dialog.dismiss()
            onLeave()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnLeave)
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    // ------------------------------------------------------------------
    // Video pick + probe (shared by every tool).
    // ------------------------------------------------------------------

    private fun pickVideoThen(action: () -> Unit) {
        singleVideoCallback = { uri ->
            inputUri = uri
            // v0.1.198 Fix 4: show "Loading video…" IMMEDIATELY
            // when the picker returns, then copy + probe on a
            // BACKGROUND thread. (Was all synchronous on the main
            // thread with no feedback — the UI froze until the tool
            // screen finally appeared.)
            val loading = showCompressLoadingDialog("Preparing your video…", "Loading video…")
            Thread {
                try {
                    inputSize = FileUtils.fileSize(contentResolver, uri)
                    inputName = FileUtils.fileName(contentResolver, uri)
                    var pickStorageFull = false
                    // Convert default (user 2026-11-24): a new video always
                    // starts on MP4. (Reset here, not in showConvertScreen,
                    // so Back from the result screen keeps the chosen format.)
                    convertFormat = VideoToolsEngine.ConvertFormat.MP4
                    convertRes = VideoCompressor.Resolution.ORIGINAL
                    try {
                        val oldInput = inputFile
                        inputFile = FileUtils.copyUriToCache(
                            this, uri, "input_${System.currentTimeMillis()}.mp4"
                        ) { pickStorageFull = true }
                        // v0.1.364 (M8): the copied file's ACTUAL
                        // length is the input size — a cloud
                        // provider may omit SIZE (or report 0),
                        // and comparing results against that
                        // bogus size falsely showed "Already
                        // optimized" with no Save.
                        inputFile?.let {
                            if (it.exists() && it.length() > 0) {
                                inputSize = it.length()
                            }
                        }
                        // v0.1.270 (C5): the input is a long job's
                        // file — register it in-use so cleanExpired
                        // cannot delete it mid-encode (its
                        // lastModified never changes while the job
                        // runs, so it ages past the duration), and
                        // drop the previous input's registration.
                        // Unregistered again in onDestroy.
                        oldInput?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
                        inputFile?.let { if (it.exists()) CacheManager.markInUse(it) }
                    } catch (t: Throwable) {
                        runOnUiThread { toast("Could not read this video: ${t.message ?: "unknown error"}") }
                        inputFile = null
                    }
                    probeInfo = inputFile?.takeIf { it.exists() && it.length() > 0 }
                        ?.let { VideoToolsEngine.probe(it.absolutePath) }
                    runOnUiThread {
                        try { loading.dialog.dismiss() } catch (_: Throwable) { }
                        // V-M9: copyUriToCache returns null when the
                        // stream is null / 0 bytes were copied — a
                        // 0-byte file must never open a tool screen
                        // (it only fails later with a cryptic
                        // FFmpeg error).
                        val picked = inputFile
                        if (picked != null && picked.exists() && picked.length() > 0) {
                            // v0.1.200: a new video invalidates the old
                            // Smart results. Without this, showSmartScreen
                            // re-displays the previous video's results
                            // under the new file card (stale sizes,
                            // stale saved%, 1080p shown for a 480p video).
                            // Tab-switch restore is unaffected — this
                            // only runs on a new pick.
                            smartResults.clear()
                            smartSelected = -1
                            // v0.1.356: honest notes — re-encodes
                            // are 8-bit SDR and keep the first
                            // audio track only.
                            // v0.1.358 (M11, disclosure only):
                            // HDR + extra tracks both shown —
                            // the old else-if hid the track
                            // warning on HDR videos.
                            val pi = probeInfo
                            val notes = mutableListOf<String>()
                            if (pi != null && pi.isHdr) {
                                notes.add(
                                    "HDR video: colours may look lighter after processing"
                                )
                            }
                            if (pi != null &&
                                (pi.audioCount > 1 || pi.subtitleCount > 0)
                            ) {
                                notes.add(
                                    "Extra audio/subtitle tracks are not kept"
                                )
                            }
                            if (notes.isNotEmpty()) {
                                toast(notes.joinToString(". "))
                            }
                            action()
                        } else if (pickStorageFull) {
                            // v0.1.364 (M12): honest early fail —
                            // the copy could not fit, the video
                            // itself may be perfectly readable.
                            toast("Not enough storage — free some space and try again")
                        } else {
                            toast("Could not read this video")
                        }
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        try { loading.dialog.dismiss() } catch (_: Throwable) { }
                        toast("Could not read this video: ${t.message ?: "unknown error"}")
                    }
                }
            }.start()
        }
        pickerFlowActive = true
        pickSingleVideo.launch("video/*")
    }

    /** File info card: name + size + duration + resolution. */
    private fun fileInfoCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val name = TextView(this).apply {
            text = inputName
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val p = probeInfo
        val details = StringBuilder(FileUtils.formatSize(inputSize))
        if (p != null) {
            if (p.durationMs > 0) details.append("  •  ").append(formatDuration(p.durationMs))
            if (p.width > 0 && p.height > 0) details.append("  •  ${p.width}×${p.height}")
            if (!p.hasAudio) details.append("  •  no audio")
        }
        val info = TextView(this).apply {
            text = details.toString()
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        card.addView(name)
        card.addView(info)
        return card
    }

    /** Quick Compress top (user 2026-11-24): SMALL preview on the
     * LEFT + video info beside it (name, size, duration,
     * resolution). Tap the preview to play / pause it. */
    private fun quickHeaderCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val preview = ExoVideoView(this).apply {
            // Square thumbnail (user 2026-11-24): video center-crops
            // to fill the square, professional — never stretched.
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
        inputUri?.let { preview.setVideoURI(it) }
        // In-app playback (user 2026-11-24): tap toggles play /
        // pause inside Femilaa — no external app, no error dialog.
        preview.onPrepared = {
            try {
                preview.seekTo(1000)
            } catch (_: Throwable) {
            }
        }
        preview.onError = {
            toast("Couldn't play this video")
        }
        preview.setOnClickListener {
            val uri = inputUri ?: return@setOnClickListener
            showFullScreenPlayer(uri)
        }
        activeVideoViews.add(preview)
        card.addView(preview)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        val name = TextView(this).apply {
            text = inputName
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val p = probeInfo
        val details = StringBuilder(FileUtils.formatSize(inputSize))
        if (p != null) {
            if (p.durationMs > 0) details.append("  •  ").append(formatDuration(p.durationMs))
            if (p.width > 0 && p.height > 0) details.append("  •  ${p.width}×${p.height}")
            if (!p.hasAudio) details.append("  •  no audio")
        }
        val meta = TextView(this).apply {
            text = details.toString()
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val hint = TextView(this).apply {
            text = "Tap preview to open"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        info.addView(name)
        info.addView(meta)
        info.addView(hint)
        card.addView(info)
        return card
    }

    private data class ProgressViews(
        val progress: LinearProgressIndicator,
        val status: TextView,
        val result: TextView
    )

    private fun progressViews(): ProgressViews {
        val progress = LinearProgressIndicator(this).apply {
            visibility = View.GONE
            setIndicatorColor(AppTheme.pick(pinkDark, 0xFFFF6FA5.toInt()))
            trackColor = AppTheme.progressTrack(0xFFF8BBD0.toInt())
            trackStopIndicatorSize = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val status = TextView(this).apply {
            text = "Ready"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val result = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_success))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        return ProgressViews(progress, status, result)
    }

    private fun addProgressViews(content: LinearLayout): ProgressViews {
        val pv = progressViews()
        content.addView(pv.progress)
        content.addView(pv.status)
        content.addView(pv.result)
        return pv
    }

    private fun engineGuard(): Boolean {
        if (!VideoCompressor.isEngineAvailable()) {
            toast("Video engine couldn't start on this phone. Please restart the app and try again.")
            return false
        }
        return true
    }

    /** V-M2: apply one progress tick to a dialog bar + % label.
     *  p < 0 is the Engine's indeterminate signal (probe failed,
     *  no duration) — show an indeterminate bar + "Working…"
     *  instead of a bar frozen at 0%. */
    private fun updateProgressViews(bar: LinearProgressIndicator, pct: TextView?, p: Int) {
        if (p < 0) {
            bar.isIndeterminate = true
            pct?.text = "Working…"
            return
        }
        bar.isIndeterminate = false
        bar.progress = p
        pct?.text = "$p%"
    }

    /** V-M4: the real CRF the Quick ladder used — compressBest's
     *  note names it (" (used CRF 33, 720p…)") when it escalated;
     *  "" means the user's own CRF won. */
    private fun parseLadderCrf(note: String, fallback: Int): Int {
        val m = Regex("used CRF (\\d+)").find(note)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: fallback
    }

    /** Recycle one Multi item's thumbnail (called when the item
     *  leaves the queue, or the queue is dropped). A recycled
     *  bitmap must never be reused, so thumb is nulled and
     *  thumbFailed reset — a fresh thumb is made if the video is
     *  picked again. Deliberately NOT called from
     *  dismissToolOverlay: the queue survives an overlay dismiss
     *  (re-entering the screen reuses the thumbs). */
    private fun recycleMultiThumb(item: MultiItem) {
        try {
            item.thumb?.recycle()
        } catch (_: Throwable) {
        }
        item.thumb = null
        item.thumbFailed = false
    }

    private fun recycleAllMultiThumbs() {
        for (item in multiSnapshot()) recycleMultiThumb(item)
    }

    // ------------------------------------------------------------------
    // Professional Saved popup for videos (same design as the image
    // SavedDialog: green check, file name, location/size/format,
    // Open / Share / Done). Videos have no thumbnail file — the
    // preview frame is shown when one was captured.
    // ------------------------------------------------------------------

    private fun showSavedVideoDialog(
        outFile: File,
        savedUri: Uri?,
        location: String,
        formatLabel: String,
        mime: String,
        thumbBitmap: Bitmap? = null,
        onDone: (() -> Unit)? = null,
        // V-M5: the name the file was SAVED as (cleanSaveName) —
        // the dialog used to show the internal temp filename.
        displayName: String? = null
    ) {
        // (v0.1.277 H-2): never show a dialog on a dead activity
        // (BadTokenException) — every Saved-dialog caller goes
        // through here, and saveVideoAndShow's background copy can
        // finish after the user has left.
        if (isDestroyed || isFinishing) return
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val density = resources.displayMetrics.density
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = (1 * density).toInt().coerceAtLeast(1)
            strokeColor = com.hakunaa.app.core.AppTheme.liteBorder()
            setCardBackgroundColor(getColor(R.color.femilaa_surface))
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                (24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (20 * density).toInt()
            )
        }
        val icon = TextView(this).apply {
            text = "✓"
            textSize = 24f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.femilaa_success))
            }
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Saved"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        val thumb = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (160 * density).toInt(), (90 * density).toInt()
            ).apply { topMargin = (16 * density).toInt() }
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(getColor(R.color.femilaa_outline))
                cornerRadius = 12f * density
            }
            clipToOutline = true
            visibility = if (thumbBitmap != null) View.VISIBLE else View.GONE
        }
        if (thumbBitmap != null) thumb.setImageBitmap(thumbBitmap)
        val name = TextView(this).apply {
            text = displayName ?: outFile.name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val details = TextView(this).apply {
            text = "$location  •  ${FileUtils.formatSize(outFile.length())}  •  $formatLabel"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (4 * density).toInt(), 0, 0)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        fun actionBtn(text: String, filled: Boolean): TextView {
            return popupPillButton(text, filled) {}.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setPadding(dp(20), 0, dp(20), 0)
            }
        }
        val openBtn = actionBtn("Open", false)
        val shareBtn = actionBtn("Share", false)
        val doneBtn = actionBtn("Done", true)
        // v0.1.364 (Low): one tap only — a double-tap opened
        // two viewers/choosers. "No app" is claimed only for
        // a real ActivityNotFound; any other failure (grant,
        // legacy-storage URI) says so honestly.
        var dialogActionTaken = false
        openBtn.setOnClickListener {
            if (dialogActionTaken) return@setOnClickListener
            dialogActionTaken = true
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(savedUri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                toast("No app can open this file")
            } catch (_: Throwable) {
                toast("Couldn't open this file")
            }
            dialog.dismiss()
        }
        shareBtn.setOnClickListener {
            if (dialogActionTaken) return@setOnClickListener
            dialogActionTaken = true
            try {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, savedUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Share"))
            } catch (_: ActivityNotFoundException) {
                toast("No app can share this file")
            } catch (_: Throwable) {
                toast("Couldn't share")
            }
            dialog.dismiss()
        }
        doneBtn.setOnClickListener {
            dialog.dismiss()
            onDone?.invoke()
        }
        buttons.addView(openBtn)
        buttons.addView(shareBtn)
        buttons.addView(doneBtn)
        inner.addView(icon)
        inner.addView(title)
        inner.addView(thumb)
        inner.addView(name)
        inner.addView(details)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        try {
            dialog.show()
        } catch (_: Throwable) {
            // Window gone between the guard at the top and the
            // show — never crash the save flow for it (the file
            // is already saved; the dialog is just the notice).
        }
    }

    // v0.1.250: saved files must get a CLEAN name, not the internal
    // temp name. saveVideoAndShow used outFile.name — the cache temp
    // file is named femilaa_smart_720p_1796276619264.mp4, so the saved
    // file in Movies/Femilaa got that ugly name and the Files tab
    // showed it (user 2026-12-03: "edhumyae ila. Worst"). Clean name
    // = original video name + "_compressed" + extension (same pattern
    // as Multi's multiOutputName). Falls back to the readable part of
    // the temp name, then a timestamped name — never the raw temp name.
    private fun cleanSaveName(outFile: File): String {
        val ext = outFile.name.substringAfterLast('.', "").ifEmpty { "mp4" }
        val base = inputName.substringBeforeLast('.', inputName)
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .takeIf { it.isNotEmpty() }
        if (base != null) return "${base}_compressed.$ext"
        val readable = outFile.name.removePrefix("femilaa_")
            .substringBeforeLast(".")
            .replace(Regex("_?\\d{10,}.*$"), "").trim('_')
            .replace("_", " ")
            .takeIf { it.isNotBlank() }
        if (readable != null) return "$readable.$ext"
        return "Femilaa_${System.currentTimeMillis()}.$ext"
    }

    private fun saveVideoAndShow(
        outFile: File,
        kindLabel: String,
        formatLabel: String,
        mime: String,
        kind: MediaStoreSaver.Kind = MediaStoreSaver.Kind.VIDEO,
        thumbBitmap: Bitmap? = null,
        onDone: (() -> Unit)? = null,
        // V-H4: invoked on the UI thread with the save outcome
        // (true = saved, dialog shown) — Crop / Attach use it to
        // set their status + done notification ONLY after the save
        // actually succeeded, never before.
        onSaveResult: ((Boolean) -> Unit)? = null
    ) {
        // V-H2: a double-tapped Save must not write two copies.
        // (v0.1.277 L-5): the early return stays, but it is no
        // longer silent — a second Save tap during a save tells
        // the user instead of doing nothing.
        if (saveInFlight) {
            toast("Saving…")
            return
        }
        saveInFlight = true
        val displayName = cleanSaveName(outFile)
        val location = when (kind) {
            MediaStoreSaver.Kind.VIDEO -> "Movies/Femilaa"
            MediaStoreSaver.Kind.AUDIO -> "Music/Femilaa"
            MediaStoreSaver.Kind.IMAGE -> "Pictures/Femilaa"
            else -> "Femilaa"
        }
        // V-H6: MediaStoreSaver.save streams the WHOLE file — on
        // the main thread a multi-hundred-MB result froze the UI
        // (ANR risk). The copy runs on a background thread now;
        // only the dialog / toast post back to the UI thread.
        Thread {
            val saved = try {
                MediaStoreSaver.save(this, outFile, kind, displayName, mime)
            } catch (_: Throwable) { null }
            runOnUiThread {
                saveInFlight = false
                // (v0.1.277 H-2): the activity may be gone by the
                // time the background copy finishes — showing the
                // Saved dialog then throws BadTokenException on
                // the main thread. The guard is the only
                // protection: onDestroy does not cancel this thread.
                // saveInFlight is already reset above, so a later
                // Save tap is not blocked by this return.
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (saved != null) {
                    onSaveResult?.invoke(true)
                    showSavedVideoDialog(outFile, saved, location, formatLabel, mime, thumbBitmap, onDone, displayName)
                } else {
                    onSaveResult?.invoke(false)
                    toast("Done, but couldn't save — please try again")
                    onDone?.invoke()
                }
            }
        }.start()
    }

    override fun onDestroy() {
        // v0.1.270 (C5): drop the in-use registrations — the
        // activity is going away, so the single input and every
        // Multi queue input are no longer a live job's files and
        // normal cache expiry applies again.
        inputFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
        synchronized(protectedResults) {
            for (f in protectedResults) {
                try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
            }
            protectedResults.clear()
        }
        for (item in multiSnapshot()) {
            try { CacheManager.unmarkInUse(item.file) } catch (_: Throwable) { }
        }
        closeFullScreenPlayer()
        releaseAudioResultPlayer()
        // V-H1: invalidate any onDone queued after the activity is
        // gone, and drop the Multi thumbnails (bitmaps are never
        // reused after destroy).
        singleRunGeneration++
        singleRunActive = false
        recycleAllMultiThumbs()
        VideoCompressor.cancel()
        VideoToolsEngine.cancel()
        // v0.1.245: hide the single-compress notification so no
        // stale notification stays if the app is killed mid-compress.
        hideSingleCompressNotification()
        // v0.1.217: a Multi queue may still be running — stop its
        // foreground service (the worker sees multiCancelled /
        // isDestroyed and exits on its own).
        MultiCompressService.timeoutHandler = null
        if (multiWorkerAlive) {
            multiCancelled = true
            try { MultiCompressService.stop(this) } catch (_: Throwable) { }
            if (multiNotifFallback) {
                multiNotifFallback = false
                try {
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(4101)
                } catch (_: Throwable) { }
            }
        }
        super.onDestroy()
    }

    // v0.1.267: background-visibility flag for the "done"
    // notification — an encode's onDone runs on the UI thread
    // even when the app is in the background, so the result
    // screen is built either way; the notification only fires
    // when the user is NOT looking at the app.
    private var activityVisible = false

    override fun onResume() {
        super.onResume()
        activityVisible = true
        // Clear a stale "done" notification if the user came back
        // via recents instead of tapping it.
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(doneNotifId)
        } catch (_: Throwable) {
        }
    }

    override fun onPause() {
        super.onPause()
        activityVisible = false
    }

    // ------------------------------------------------------------------
    // Compress screen — Quick / Smart / Advanced tabs, same picked
    // video. One overlay, tabs rebuild the options area.
    // ------------------------------------------------------------------

    private var activeVideoViews = mutableListOf<ExoVideoView>()
    private var smartPreviewView: ExoVideoView? = null

    // Full-screen player (user 2026-11-24): every Play / preview
    // opens this professional full-screen player.
    private var fullScreenRoot: ViewGroup? = null
    private var fullScreenPlayer: ExoVideoView? = null
    private var fullScreenHandler: Handler? = null
    private var fullScreenTick: Runnable? = null

    private fun showCompressScreen(tab: Int) {
        compressTab = tab
        smartRunning = false
        // v0.1.198 Fix 5: Smart is a FIXED screen (no tabs, no
        // scroll) — built separately in showSmartScreen.
        if (compressTab == 1) {
            showSmartScreen()
            return
        }
        // Header a little higher (user 2026-11-24): top extra
        // 16dp -> 8dp.
        // v0.1.207 Advanced: fillViewport + a weight-1 spacer pin
        // the Compress button to the bottom (single screen, no
        // scroll). v0.1.213 (user 2026-12-01 07:17 IST, screenshot
        // 37388_23_p8qi.jpg): "Quick Compress laa.. Una yaru Scroll
        // aa Matha sonna.. Na unta solave ila. It's a worst
        // behavior." — Quick must NOT scroll either.
        // v0.1.214 (user 2026-12-01 07:54 IST, screenshot
        // 37404_26_734q.jpg): "Quick la still scrolling a iruku,
        // but I need fixed.. With perfect, also more button
        // damaged." The ScrollView + fillViewport did NOT stop the
        // scroll — the content is ~50dp taller than the screen, so
        // it still scrolls a little and the Compress button is cut
        // off. Quick now uses newFixedToolOverlay (NO ScrollView
        // at all — physically cannot scroll), and its content is
        // compacted to fit (optionRow padding 12dp -> 8dp, More
        // chip padding reduced + single-line). Advanced KEEPS the
        // ScrollView (fillViewport) — it fits and the user has not
        // complained about it. Quick ONLY.
        val content = if (compressTab == 0) {
            newFixedToolOverlay("Compress Video", 8)
        } else {
            newToolOverlay("Compress Video", 8, fillViewport = true)
        }
        // v0.1.204 Advanced redesign (user 2026-11-30): NO tabs
        // anywhere now. Quick lost them 2026-11-24, Smart lost
        // them in v0.1.198 Fix 5, Advanced loses them here — the
        // Advanced screen is a standalone screen.
        // Top — Quick AND Advanced both get the small left preview +
        // info beside it (user 2026-11-30 20:32 IST: "Mela Preview
        // na solra mari panu" — the Quick preview style, already
        // done, now on Advanced too; this also fixes the space and
        // alignment). v0.1.212: Advanced no longer uses the
        // full-width text-only fileInfoCard() on this screen.
        // (User 2026-11-30 20:58 IST: "But preview nee mathave ila"
        // — the preview was missing from Advanced in v0.1.211.)
        content.addView(quickHeaderCard())
        val optionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Quick only: options area takes the leftover height
            // (weight 1) and buildQuickOptions spreads it between
            // its sections with flex spacers — no dead empty space
            // above the Compress button on tall screens. Advanced
            // keeps wrap-content + the weight-1 spacer below.
            layoutParams = if (compressTab == 0) {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        }
        val actionBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        content.addView(optionsBox)
        // v0.1.213: weight-1 spacer pushes the Compress button to
        // the bottom of the screen — for BOTH Quick and Advanced
        // now (Quick used to scroll; the user says that is the
        // "worst behavior" and never asked for it).
        content.addView(View(this).apply {
            // Quick: optionsBox (weight 1, spacers inside) already
            // absorbs the leftover height, so this is just a small
            // fixed gap above the pinned Compress button.
            // Advanced: weight-1 spacer as before.
            layoutParams = if (compressTab == 0) {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(4)
                )
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
        })
        content.addView(actionBox)
        val pv = addProgressViews(content)
        // No "Ready" status line — Quick (user 2026-11-24) and
        // Advanced (user 2026-11-30): the Compress button is the
        // last thing on the screen. Both use a popup for progress.
        pv.status.visibility = View.GONE
        pv.result.visibility = View.GONE
        val resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        content.addView(resultBox)
        when (compressTab) {
            0 -> buildQuickOptions(optionsBox, actionBox, pv, resultBox)
            else -> buildAdvancedOptions(optionsBox, actionBox, pv, resultBox)
        }
    }

    /** Smart Compress — FIXED screen (v0.1.198 Fix 5). No tabs, no
     * scroll: file info + preview + Play preview on top, an EMPTY
     * middle (weight 1) where progress + results appear, and at
     * the bottom "Save selected" (only once results exist) above
     * "Analyze & Compress" (always visible, pinned). No explain
     * text, no "Done" button — the X in the header closes it. */
    private fun showSmartScreen() {
        smartRunning = false
        val content = newFixedToolOverlay("Compress Video", 8)
        // v0.1.199 redesign: header card with a 96dp SQUARE preview
        // on the LEFT + file info beside it (same as Quick
        // Compress) — tap the preview to play full-screen. This
        // replaces the old 200dp preview + "Play preview" pill.
        content.addView(quickHeaderCard())
        // Middle: weight 1 — EMPTY at first; the progress bar +
        // status + result rows appear here.
        val middleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        content.addView(middleBox)
        // Smart instructions card (v0.1.201): fills the empty
        // middle with what Smart does. It STAYS visible while
        // compressing and after results (user 2026-11-28) — the
        // progress bar runs in the space BELOW it, and the
        // results appear there too, on this same screen.
        val infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(1), AppTheme.border(pinkBorder))
            }
        }
        infoCard.addView(TextView(this).apply {
            text = "How Smart works"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        val howSteps = listOf(
            "Smart tries different settings on your video",
            "4 best results at one time - pick the best",
            "Takes a little extra time, but worth it"
        )
        for ((i, step) in howSteps.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            row.addView(TextView(this).apply {
                text = "${i + 1}"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(AppTheme.text(Color.WHITE))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(AppTheme.bg(pinkDark))
                }
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                    marginEnd = dp(10)
                }
            })
            row.addView(TextView(this).apply {
                text = step
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            infoCard.addView(row)
        }
        middleBox.addView(infoCard)
        // Priority options (v0.1.201): what matters most — sets
        // which of the 3 Smart results is selected by default.
        // These + the info card are ONE "info section": visible
        // while picking / compressing, HIDDEN when the results
        // come (user 2026-11-28 — results get the whole screen,
        // clear like the 37044.mp4 screenshot).
        val priorityLabel = sectionLabel("What matters most to you?")
        middleBox.addView(priorityLabel)
        val priorityChips = chipRow(
            listOf("Best Quality", "Balanced", "Smallest Size"),
            smartPriority
        ) { idx -> smartPriority = idx }
        middleBox.addView(priorityChips)
        val priorityHint = TextView(this).apply {
            text = "Smart will select the best result for you."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        middleBox.addView(priorityHint)
        // Show/hide the whole info section (instructions card +
        // priority options). Progress time = visible; results
        // time = hidden so the 4 results get the full screen.
        fun setInfoVisible(v: Boolean) {
            val vis = if (v) View.VISIBLE else View.GONE
            infoCard.visibility = vis
            priorityLabel.visibility = vis
            priorityChips.visibility = vis
            priorityHint.visibility = vis
        }
        val pv = addProgressViews(middleBox)
        // Progress bar — thin and professional with breathing room
        // (user 2026-11-28: the 10dp bar was "romba bold, not
        // good"; it needs a little space and to sit below, perfect).
        // 6dp is clear but not heavy. Smart-only — other tools
        // keep the default thin bar.
        pv.progress.trackThickness = dp(6)
        (pv.progress.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = dp(20)
            bottomMargin = dp(12)
        }
        // Empty middle at first — hide the status/result lines
        // until a compress run starts (the Analyze button shows
        // them again before calling runSmart).
        pv.status.visibility = View.GONE
        pv.result.visibility = View.GONE
        val resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // Results scroll if the screen is short (user 2026-11-28:
        // space management must be perfect — the 3 result rows
        // get the remaining space and scroll instead of clipping).
        val resultScroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isVerticalScrollBarEnabled = false
        }
        resultScroll.addView(resultBox)
        middleBox.addView(resultScroll)
        // Bottom: "Save selected" (hidden until results exist)
        // directly above "Analyze & Compress".
        smartSaveBtn = actionButton("Save selected") {
            val sel = smartResults.getOrNull(smartSelected) ?: return@actionButton
            pv.status.visibility = View.VISIBLE
            pv.status.text = "Saving ${sel.label} version…"
            // (v0.1.277 L-3): hook the save outcome — without
            // onSaveResult the status stayed "Saving…" forever
            // after the Saved dialog (and a failed save left no
            // status at all, only a toast).
            saveVideoAndShow(sel.file, "Movies/Femilaa", "MP4", "video/mp4") { savedOk ->
                pv.status.text = if (savedOk) "Done — saved to Movies/Femilaa"
                else "Done, but couldn't save"
            }
        }.apply {
            visibility = View.GONE
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(12) }
        }
        content.addView(smartSaveBtn)
        smartAnalyzeBtn = actionButton("Analyze & Compress") {
            // Progress time: the info section (instructions +
            // options) stays visible and the progress bar runs
            // below it. When the results are ready, the info
            // section hides so the results get the full screen.
            setInfoVisible(true)
            pv.status.visibility = View.VISIBLE
            pv.result.visibility = View.VISIBLE
            runSmart(pv, resultBox) { setInfoVisible(false) }
        }.apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(12) }
        }
        content.addView(smartAnalyzeBtn)
        // Fresh screen (no results yet): Analyze visible, Save
        // hidden. smartAnalyzeBtn is a field — a previous run hid
        // it, so reset it here, otherwise a new video would open
        // Smart with no way to start.
        if (smartResults.isEmpty()) {
            smartAnalyzeBtn?.visibility = View.VISIBLE
            smartSaveBtn?.visibility = View.GONE
        }
        // If results already exist (re-entering Smart), show them
        // again — info section hidden, results get the full screen.
        if (smartResults.isNotEmpty()) {
            setInfoVisible(false)
            showSmartResults(pv, resultBox)
        }
    }

    private fun codecChips(selected: VideoCompressor.Codec, onSelect: (VideoCompressor.Codec) -> Unit): LinearLayout {
        val h265Ok = VideoCompressor.isPlaybackSupported("video/hevc")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val h264 = chip("H.264", selected == VideoCompressor.Codec.H264) {}
        val h265 = chip(if (h265Ok) "H.265" else "H.265 (not supported)", selected == VideoCompressor.Codec.H265) {}
        // Listeners set AFTER both chips exist (kotlinc forward
        // references fail — a lambda may not reference a view
        // declared later).
        h264.setOnClickListener {
            onSelect(VideoCompressor.Codec.H264)
            setChipSelected(h264, true)
            setChipSelected(h265, false)
        }
        h265.setOnClickListener {
            if (!h265Ok) return@setOnClickListener
            // v0.1.252 (user 2026-12-03 17:04 IST): H.265 warning
            // popup (mockup h265-warning-popup-v1.png, approved
            // "Yess.. Superb.." 17:07 IST). H.265 is not supported
            // on all phones — warn first; the codec only changes
            // after the user picks in the popup.
            showH265WarningPopup(
                onUseH264 = {
                    onSelect(VideoCompressor.Codec.H264)
                    setChipSelected(h264, true)
                    setChipSelected(h265, false)
                },
                onKeepH265 = {
                    onSelect(VideoCompressor.Codec.H265)
                    setChipSelected(h264, false)
                    setChipSelected(h265, true)
                }
            )
        }
        if (!h265Ok) {
            h265.alpha = 0.5f
        }
        for (c in listOf(h264, h265)) {
            c.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            row.addView(c)
        }
        return row
    }

    /** H.265 warning popup (v0.1.252, Quick Compress only).
     * Mockup h265-warning-popup-v1.png, user-approved "Yess..
     * Superb.." 2026-12-03 17:07 IST. Amber ! icon, title, the
     * warning, two buttons: "Use H.264 (Recommended)" (pink) switches
     * back to H.264; "Keep H.265" stays on H.265. Dismissing the
     * dialog (back / outside tap) changes nothing. */
    private fun showH265WarningPopup(
        onUseH264: () -> Unit,
        onKeepH265: () -> Unit
    ) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // Amber warning icon.
        val iconBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(AppTheme.bg(0xFFFFF3E0.toInt()))
        }
        val iconWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = iconBg
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        iconWrap.addView(TextView(this).apply {
            text = "!"
            textSize = 30f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(0xFFFF9800.toInt()))
            gravity = Gravity.CENTER
        })
        card.addView(iconWrap)
        card.addView(TextView(this).apply {
            text = "H.265 may not play everywhere"
            textSize = 19f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        card.addView(TextView(this).apply {
            text = "H.265 makes smaller files, but some phones can't play H.265 videos.\n\nIf you're not sure about this, use H.264 — it works on every phone."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        // Primary: Use H.264 (Recommended).
        card.addView(TextView(this).apply {
            text = "Use H.264 (Recommended)"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(pinkDark))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
            setOnClickListener {
                dialog.dismiss()
                onUseH264()
            }
        })
        // Secondary: Keep H.265.
        card.addView(TextView(this).apply {
            text = "Keep H.265"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(0xFFCFD8DC.toInt()))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                dialog.dismiss()
                onKeepH265()
            }
        })
        outer.addView(card)
        dialog.setContentView(outer)
        // v0.1.255 (user 2026-12-03 18:12 IST): the popup was BROKEN
        // — narrow, title wrapping ("everyw here"), body and buttons
        // cut off. Root cause: no window width was set, so the
        // Dialog wrapped to a narrow width. Every other dialog in
        // this file sets MATCH_PARENT width — this one was missing it.
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** The 9 resolutions (label + enum), shared by the Quick /
     *  Convert chips and the Advanced Resolution popup. */
    private fun resolutionOpts(): List<Pair<String, VideoCompressor.Resolution>> = listOf(
        "Original" to VideoCompressor.Resolution.ORIGINAL,
        "1080p" to VideoCompressor.Resolution.P1080,
        "960p" to VideoCompressor.Resolution.P960,
        "720p" to VideoCompressor.Resolution.P720,
        "640p" to VideoCompressor.Resolution.P640,
        "480p" to VideoCompressor.Resolution.P480,
        "360p" to VideoCompressor.Resolution.P360,
        "320p" to VideoCompressor.Resolution.P320,
        "240p" to VideoCompressor.Resolution.P240
    )

    private fun resolutionChips(selected: VideoCompressor.Resolution, onSelect: (VideoCompressor.Resolution) -> Unit): LinearLayout {
        // v0.1.204: all 9 resolutions (user 2026-11-30) — wraps
        // into rows via chipRows. Applies to Quick too (the
        // user agreed the expansion covers Quick/Advanced/Convert).
        val opts = resolutionOpts()
        return chipRows(opts.map { it.first }, opts.indexOfFirst { it.second == selected }) { i ->
            onSelect(opts[i].second)
        }
    }

    /** Quick Resolution — compact single row (v0.1.213, user
     *  2026-12-01 07:18 IST, clarified 07:21 IST): Original, 1080p,
     *  720p, 480p + a "More" chip. Tapping "More" opens a POPUP
     *  (showPickerPopup, the previous picker style) with 960p, 640p,
     *  360p, 320p, 240p — user 07:21 IST: "Ila more tap pana..
     *  Popup la varanum." (The earlier "Not a preview, Previous"
     *  07:19 IST meant NOT an inline expansion — the More options
     *  come in a popup, the previous picker style — so the inline
     *  second row is NOT used.) If a "More" resolution is selected,
     *  the More chip shows its label (e.g. "960p") and is
     *  highlighted. No scroll, fixed layout, excellent space
     *  management: the Resolution section is 1 row by default
     *  instead of 3. Quick ONLY — Convert keeps the shared
     *  resolutionChips (all 9 inline). */
    private fun quickResolutionRow(selected: VideoCompressor.Resolution, onSelect: (VideoCompressor.Resolution) -> Unit): LinearLayout {
        val mainOpts = listOf(
            "Original" to VideoCompressor.Resolution.ORIGINAL,
            "1080p" to VideoCompressor.Resolution.P1080,
            "720p" to VideoCompressor.Resolution.P720,
            "480p" to VideoCompressor.Resolution.P480
        )
        val moreOpts = listOf(
            "960p" to VideoCompressor.Resolution.P960,
            "640p" to VideoCompressor.Resolution.P640,
            "360p" to VideoCompressor.Resolution.P360,
            "320p" to VideoCompressor.Resolution.P320,
            "240p" to VideoCompressor.Resolution.P240
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        var current = selected
        val mainChips = mutableListOf<TextView>()
        lateinit var moreChip: TextView
        fun moreLabel(): String {
            val hit = moreOpts.firstOrNull { it.second == current }
            return hit?.first ?: "More"
        }
        fun refresh() {
            for ((i, c) in mainChips.withIndex()) setChipSelected(c, mainOpts[i].second == current)
            moreChip.text = moreLabel()
            setChipSelected(moreChip, moreOpts.any { it.second == current })
        }
        for ((label, res) in mainOpts) {
            val c = chip(label, res == current) {
                current = res
                onSelect(res)
                refresh()
            }
            // v0.1.214 (user 2026-12-01 07:54 IST, screenshot
            // 37404_26_734q.jpg): the "More" chip was DAMAGED —
            // its text wrapped to 2 lines ("Mor" / "e") because
            // the 5 chips (Original/1080/720/480/More) were ~1dp
            // too wide for one row. Each chip uses 8dp horizontal
            // padding and maxLines = 1, so all 5 fit on ONE line
            // with no wrapping. v0.1.214 GLOBAL (user 2026-12-01
            // 07:59 IST): "En Mobile ku matu ilaa.. Perfect aa
            // global aa Ella Device kum, excellent a fit aaganum."
            // v0.1.215 (user 2026-12-01 08:15 IST, screenshot
            // 37407_28_hzkx.jpg): "resolution options um inu
            // perusa veikalam perfect size la, now romba small
            // Extra empty spaces tha varuthu... right end vara
            // options veikalam perfect size laa." The v0.1.214
            // chips were TOO SMALL and stopped short of the right
            // end. Now each chip keeps WRAP_CONTENT width PLUS
            // weight 1f — LinearLayout first sizes it to its
            // text, then shares the row's leftover space equally,
            // so every chip grows wider AND the row fills to the
            // right end in perfect size. Vertical padding is 12dp
            // (taller, bigger chips). "Original" keeps its natural
            // (longer) width, so it never squeezes or wraps.
            // Quick ONLY.
            c.setPadding(dp(8), dp(12), dp(8), dp(12))
            c.maxLines = 1
            c.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { marginEnd = dp(6) }
            mainChips.add(c)
            row.addView(c)
        }
        // "More" opens a POPUP with the remaining resolutions
        // (v0.1.213, user 07:21 IST: "Popup la varanum").
        moreChip = chip(moreLabel(), moreOpts.any { it.second == current }) {
            val selMore = moreOpts.indexOfFirst { it.second == current }.coerceAtLeast(0)
            showPickerPopup("Resolution", null, moreOpts.map { it.first }, selMore) { i ->
                current = moreOpts[i].second
                onSelect(current)
                refresh()
            }
        }
        // v0.1.214: same anti-wrap fix as the main chips (8dp
        // padding, single line) — global fit, see above.
        // v0.1.215: same as the main chips — weight 1f so it grows
        // with the row to the right end, 12dp vertical padding.
        moreChip.setPadding(dp(8), dp(12), dp(8), dp(12))
        moreChip.maxLines = 1
        moreChip.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            1f
        ).apply { marginEnd = dp(0) }
        row.addView(moreChip)
        refresh()
        return row
    }

    // ---- Quick ----

    private fun buildQuickOptions(
        optionsBox: LinearLayout,
        actionBox: LinearLayout,
        pv: ProgressViews,
        resultBox: LinearLayout
    ) {
        optionsBox.addView(sectionLabel("QUALITY"))
        // V-M4 (option C): the Options labels show NO CRF numbers
        // any more (just High / Balanced / Low / Lowest) — the
        // ladder can escalate past the picked CRF, so the number
        // was a promise the result could not keep. The REAL CRF is
        // shown on the result screen instead (showQuickResult).
        val qualities = listOf(
            Triple("High", "Estimated 20–40% smaller", 23),
            Triple("Balanced", "Estimated 40–60% smaller", 28),
            Triple("Low", "Estimated 60–75% smaller", 33),
            Triple("Lowest", "Estimated 75–90% smaller", 38)
        )
        val rows = mutableListOf<LinearLayout>()
        for ((name, detail, crf) in qualities) {
            val row = optionRow(name, detail, crf == quickCrf) {
                quickCrf = crf
                for ((i, r) in rows.withIndex()) setOptionRowSelected(r, qualities[i].third == quickCrf)
            }
            rows.add(row)
            optionsBox.addView(row)
        }
        optionsBox.addView(flexSpacer())
        optionsBox.addView(sectionLabel("RESOLUTION"))
        // v0.1.213 (user 2026-12-01 07:18 IST): Quick uses the
        // compact Resolution row (Original/1080/720/480 + More) —
        // NOT the shared resolutionChips (all 9 inline, 3 rows).
        // Convert keeps resolutionChips unchanged.
        optionsBox.addView(quickResolutionRow(quickRes) { quickRes = it })
        optionsBox.addView(flexSpacer())
        optionsBox.addView(sectionLabel("CODEC"))
        optionsBox.addView(codecChips(quickCodec) { quickCodec = it })
        // v0.1.213 fix REVERTED (user 2026-12-01 07:21 IST):
        // "Please Don't touch other this, without my permission."
        // The INSTRUCTIONS section is RESTORED — I removed it to
        // save ~90dp for the no-scroll fix, but the user never
        // gave permission to remove it (it was added 2026-11-24 on
        // their request). The no-scroll fix now relies on the
        // compact Resolution row (v0.1.213: 1 row + More instead of
        // 3 rows) for the space saving, NOT on removing content.
        optionsBox.addView(flexSpacer())
        optionsBox.addView(sectionLabel("INSTRUCTIONS"))
        // (audit M-V3): NO "4K reduced to 1080p" line here — it was
        // false. Quick defaults to Resolution.ORIGINAL and
        // compressBest never downscales on its own, so a 4K video
        // stays 4K unless the user picks a lower resolution.
        val lines = listOf(
            "Pick a quality, resolution and codec, then press Compress.",
            "Actual reduction may vary by the original video’s quality, bitrate, resolution and format."
        )
        for ((index, line) in lines.withIndex()) {
            val tv = TextView(this).apply {
                textSize = 13f
                text = if (index == 1) {
                    // v0.1.362: exact hanging indent — measure the
                    // real "•  " prefix width with this TextView's
                    // paint so the wrapped 2nd line ("bitrate…")
                    // starts exactly under the "A" of "Actual",
                    // not a fixed dp guess (15dp sat too far right).
                    val indentPx = kotlin.math.ceil(paint.measureText("•  ")).toInt()
                    SpannableString("•  $line").apply {
                        setSpan(
                            LeadingMarginSpan.Standard(0, indentPx),
                            0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                } else {
                    "•  $line"
                }
                setTextColor(getColor(R.color.femilaa_text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            optionsBox.addView(tv)
        }
        val btn = actionButton("Compress") { runQuick(pv, resultBox) }
        actionBox.addView(btn)
    }

    /** Professional compress loading popup (Quick, user 2026-11-24):
     * title + status + progress bar + percent. Non-cancelable
     * while compressing. */
    private class CompressLoadingDialog(
        val dialog: Dialog,
        val progress: LinearProgressIndicator,
        val percent: TextView,
        val status: TextView
    )

    /** Loading popup used by Quick / Smart / Advanced / Convert /
     * video loading. v0.1.199: an optional Cancel button — passed
     * ONLY by runConvert (user 2026-11-27); the other callers
     * leave it off. The button dismisses this dialog itself, then
     * invokes onCancel (the caller stops the engine). */
    private fun showCompressLoadingDialog(
        statusText: String,
        titleText: String = "Compressing…",
        showCancel: Boolean = false,
        onCancel: (() -> Unit)? = null
    ): CompressLoadingDialog {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val title = TextView(this).apply {
            text = titleText
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
        }
        val status = TextView(this).apply {
            text = statusText
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val progress = LinearProgressIndicator(this).apply {
            // Determinate pink bar on a light track, no stop dot at
            // the end — the default theme bar looked empty with
            // dots at both ends at low % (user screenshot).
            setIndicatorColor(AppTheme.pick(pinkDark, 0xFFFF6FA5.toInt()))
            trackColor = AppTheme.progressTrack(0xFFF8BBD0.toInt())
            trackStopIndicatorSize = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        val percent = TextView(this).apply {
            text = "0%"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(title)
        card.addView(status)
        card.addView(progress)
        card.addView(percent)
        if (showCancel) {
            val cancelBtn = popupPillButton("Cancel", false) {
                try {
                    dialog.dismiss()
                } catch (_: Throwable) {
                }
                onCancel?.invoke()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
                ).apply { topMargin = dp(16) }
            }
            card.addView(cancelBtn)
        }
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
        activeCompressDialog = dialog
        return CompressLoadingDialog(dialog, progress, percent, status)
    }

    /** Retry popup v3 holder (v0.1.350). */
    private class RetryDialog(
        val dialog: Dialog,
        val chip: TextView,
        val body: TextView,
        val progress: LinearProgressIndicator,
        val percent: TextView
    )

    /**
     * Video retry popup v3 (design
     * femilaa-retry-popup-v3-light-dark.png): ATTEMPT n OF m
     * chip, "Trying again...", honest reason, pink progress,
     * exactly ONE Cancel, auto-continues (no tap needed), no
     * rotate symbol/icon. Shown ONLY when a stronger Quick
     * attempt really starts (compressBest onRetry) — never
     * faked where no retry happens (Multi/WA single attempt,
     * Smart versions). Light/Dark Femilaa video theme.
     * Reused in place for attempt 3 (chip/body update, progress
     * resets for the new attempt, never stacked dialogs).
     */
    private fun showOrUpdateRetryDialog(
        existing: RetryDialog?,
        attempt: Int,
        total: Int,
        indeterminate: Boolean,
        onCancel: () -> Unit
    ): RetryDialog {
        val chipText = "ATTEMPT $attempt OF $total"
        val bodyText = if (attempt <= 2) {
            "The first result wasn't small enough.\nTrying a stronger setting for you..."
        } else {
            "The last result wasn't small enough.\nTrying a stronger setting for you..."
        }
        if (existing != null && existing.dialog.isShowing) {
            existing.chip.text = chipText
            existing.body.text = bodyText
            existing.progress.isIndeterminate = indeterminate
            if (!indeterminate) {
                existing.progress.progress = 0
                existing.percent.text = "0%"
            } else {
                existing.percent.text = "Working…"
            }
            return existing
        }
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(AppTheme.pick(Color.WHITE, 0xFF141A21.toInt()))
                setStroke(dp(1), AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val chip = TextView(this).apply {
            text = chipText
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.pick(pinkDark, 0xFFFF8FB3.toInt()))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(AppTheme.pick(0xFFFCE4EC.toInt(), 0xFF3A1522.toInt()))
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "Trying again..."
            textSize = 24f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.pick(0xFF111827.toInt(), Color.WHITE))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val body = TextView(this).apply {
            text = bodyText
            textSize = 15f
            setTextColor(AppTheme.pick(0xFF64748B.toInt(), 0xFFB0BEC5.toInt()))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val progress = LinearProgressIndicator(this).apply {
            setIndicatorColor(AppTheme.pick(pinkDark, 0xFFFF6FA5.toInt()))
            trackColor = AppTheme.progressTrack(0xFFF8BBD0.toInt())
            trackStopIndicatorSize = 0
            isIndeterminate = indeterminate
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
        }
        val percent = TextView(this).apply {
            text = if (indeterminate) "Working…" else "0%"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.pick(pinkDark, 0xFFFF8FB3.toInt()))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        card.addView(chip)
        card.addView(title)
        card.addView(body)
        card.addView(progress)
        card.addView(percent)
        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setTextColor(AppTheme.pick(pinkDark, 0xFFFF8FB3.toInt()))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.pick(Color.WHITE, 0xFF141A21.toInt()))
                setStroke(dp(1), AppTheme.pick(pinkDark, 0xFFFF8FB3.toInt()))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(18) }
            setOnClickListener {
                try { dialog.dismiss() } catch (_: Throwable) { }
                onCancel()
            }
        }
        card.addView(cancelBtn)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
        activeCompressDialog = dialog
        return RetryDialog(dialog, chip, body, progress, percent)
    }

    /** (v0.1.277 V-M4): the Quick ladder can escalate past the
     *  picked CRF, so the loading dialog must not promise a CRF
     *  number — the quality name is the honest label (the real
     *  CRF is shown on the result screen instead, and the Options
     *  rows already use names only). quickCrf is only ever
     *  23/28/33/38; anything else reads as Balanced. */
    private fun quickQualityName(crf: Int): String = when (crf) {
        23 -> "High"
        33 -> "Low"
        38 -> "Lowest"
        else -> "Balanced"
    }

    private fun runQuick(pv: ProgressViews, resultBox: LinearLayout) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // v0.1.364 (M12): storage precheck — fail honestly at
        // once instead of encoding into a full disk.
        if (!CacheManager.hasSpaceFor(this, input.length())) {
            pv.status.text = "Not enough storage — free some space and try again"
            toast("Not enough storage — free some space and try again")
            return
        }
        // V-H2: a double-tapped Compress must not start two ladders.
        if (singleRunActive) return
        singleRunActive = true
        // V-H1: capture the run generation — if the user leaves
        // mid-compress, onDone must do nothing (no result screen,
        // no status write, no done notification).
        val runGen = singleRunGeneration
        resultBox.removeAllViews()
        val out = protectResult(File(cacheDir, "femilaa_quick_${System.currentTimeMillis()}.mp4"))
        // v0.1.248 (user 2026-12-02 19:13 IST): Cancel button in
        // the Quick popup — same pattern as Convert (v0.1.199) and
        // Advanced (v0.1.236). Stops the encode + closes the popup;
        // onDone returns silently (a cancel is not a failure).
        var cancelled = false
        var retryDialog: RetryDialog? = null
        // One cancel path for the popup Cancel, the retry-popup
        // Cancel, the notification Cancel and the foreground-
        // service timeout: stop the ladder (token-checked, so
        // no next attempt starts), dismiss popups, clear the
        // notification, restore the screen. Temp files are
        // deleted in onDone once the ladder has really stopped.
        fun cancelQuick(timeout: Boolean) {
            if (cancelled) return
            cancelled = true
            singleRunGeneration++
            try { VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
            try { VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
            try { activeCompressDialog?.dismiss() } catch (_: Throwable) { }
            activeCompressDialog = null
            hideSingleCompressNotification()
            singleRunActive = false
            if (timeout) {
                pv.status.text =
                    "Processing stopped — Android time limit reached. Please try again."
                toast("Processing stopped — Android time limit reached")
            }
        }
        val loading = showCompressLoadingDialog(
            "${quickQualityName(quickCrf)}  •  ${quickCodec.name}  •  ${quickRes.label}",
            showCancel = true,
            onCancel = { cancelQuick(timeout = false) }
        )
        // v0.1.245: notification during Quick compress (user
        // 2026-12-02 18:47 IST: "Ella place layu Fix paniyachaa?"
        // — notification in ALL tools, not just Advanced + Smart).
        showSingleCompressNotification("Compressing video…") { timeout ->
            cancelQuick(timeout)
        }
        // V-M2: probe failed — no duration, so no % is possible.
        // VideoCompressor never sends the -1 signal, so the
        // indeterminate state is set up front here.
        val probeUnknown = (probeInfo?.durationMs ?: 0L) <= 0L
        if (probeUnknown) {
            loading.progress.isIndeterminate = true
            loading.percent.text = "Working…"
        }
        // Progress must honestly track the encode actually
        // running: each attempt shows its own real 0–99%. When a
        // stronger attempt really starts, compressBest calls
        // onRetry (v0.1.350) and the retry popup v3 replaces the
        // loading popup — progress continues there, Cancel only.
        var quickLastShown = 0
        // compressBest: the existing ladder — tries the user's
        // settings first, escalates only if the result is not
        // smaller. Never hands back a bigger file.
        // (Algorithm untouched — only the UI around it changed.)
        VideoCompressor.compressBest(
            input.absolutePath, out.absolutePath, inputSize, quickCrf, quickCodec, quickRes,
            onProgress = { p ->
                runOnUiThread {
                    if (!probeUnknown && !cancelled) {
                        // Real progress of the running encode,
                        // capped at 99 until the result is ready
                        // (onDone shows 100). Monotonic within an
                        // attempt: a late tick must never pull the
                        // bar back. onRetry resets it per attempt.
                        val shown = if (p < 0) {
                            p
                        } else {
                            quickLastShown = maxOf(quickLastShown, p.coerceIn(0, 99))
                            quickLastShown
                        }
                        val retry = retryDialog
                        if (retry != null && retry.dialog.isShowing) {
                            updateProgressViews(retry.progress, retry.percent, shown)
                        } else {
                            updateProgressViews(loading.progress, loading.percent, shown)
                        }
                        SingleCompressService.updateProgress(shown)
                    }
                }
            },
            onDone = { ok, note ->
                runOnUiThread {
                    // Progress was capped at 99 while encoding;
                    // the result is ready now, so complete it.
                    if (ok && !cancelled && !probeUnknown) {
                        updateProgressViews(loading.progress, loading.percent, 100)
                    }
                    try {
                        loading.dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                    try {
                        retryDialog?.dialog?.dismiss()
                    } catch (_: Throwable) {
                    }
                    if (cancelled) {
                        // The ladder has really stopped now —
                        // delete the partial output and every
                        // attempt temp, whichever generation this
                        // callback belongs to.
                        try { out.delete() } catch (_: Throwable) { }
                        for (i in 0..2) {
                            try { File("${out.absolutePath}.try$i.mp4").delete() }
                            catch (_: Throwable) { }
                        }
                    }
                    // (v0.1.277 V-M1): the generation check is
                    // FIRST, before any shared-state mutation or
                    // notification call — a stale onDone used to
                    // hide the notification and clear
                    // singleRunActive before the check, so it could
                    // kill a NEW run's notification and its
                    // double-tap guard. Dismissing this run's OWN
                    // dialog above stays: it is a different Dialog
                    // instance from any new run's. (v0.1.350: the
                    // ladder is token-checked, so leaving/cancelling
                    // between rungs no longer starts another rung.)
                    if (runGen != singleRunGeneration) return@runOnUiThread
                    hideSingleCompressNotification()
                    singleRunActive = false
                    // v0.1.248: user-cancelled — back to the Quick
                    // screen, silently (a cancel is not a failure).
                    if (cancelled) return@runOnUiThread
                    if (ok) {
                        notifyEncodeDoneIfBackground("Compress complete", "Tap to view your result")
                        // No direct save — result screen first.
                        // V-M4 (option C): show the CRF the ladder
                        // REALLY used, not the one the user picked.
                        showQuickResult(out, parseLadderCrf(note, quickCrf))
                    } else {
                        pv.status.text = "Failed: $note"
                        toast("Compress failed: $note")
                    }
                }
            },
            onRetry = { attempt, total ->
                // A stronger attempt really started. Posted to
                // the UI thread so it lands after any queued
                // progress ticks from the previous attempt.
                runOnUiThread {
                    if (cancelled || runGen != singleRunGeneration) {
                        return@runOnUiThread
                    }
                    quickLastShown = 0
                    // Exactly one Cancel: the loading popup goes,
                    // the retry popup (with its Cancel) takes over.
                    try { loading.dialog.dismiss() } catch (_: Throwable) { }
                    retryDialog = showOrUpdateRetryDialog(
                        retryDialog, attempt, total, probeUnknown
                    ) { cancelQuick(timeout = false) }
                }
            }
        )
    }

    /** Quick result — NEW screen, NO direct save (user 2026-11-24).
     * Small top preview + saved size + Play preview. Save saves
     * (then the professional Saved popup); Back returns to the
     * Quick options with the same video and settings. */
    private fun showQuickResult(out: File, effectiveCrf: Int = -1) {
        val after = out.length()
        // (audit M-V1, H2 pattern): the ladder normally never hands
        // back a bigger file, but if one ever reaches this screen it
        // must NOT show a negative "% smaller" in green with a Save
        // button. Bigger → red text, Back only, no Save.
        val isBigger = after >= inputSize
        // Fixed screen: flexible preview absorbs leftover height,
        // Back/Save row pinned to the bottom — no empty bottom.
        val content = newFixedToolOverlay("Result")
        val preview = ExoVideoView(this).apply {
            // Flexible preview (weight 1, min 180dp): tall screens
            // grow the preview instead of leaving dead space
            // below the Back/Save row. FIT aspect, never stretched.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
            minimumHeight = dp(180)
        }
        preview.setVideoURI(Uri.fromFile(out))
        // Tap the preview to play / pause in place (same as the
        // Cutter + Quick / Advanced header previews). Without
        // this the frame was static and tapping it did nothing,
        // so it looked broken half the time.
        preview.setOnClickListener {
            try {
                if (preview.isPlaying()) preview.pause() else preview.start()
            } catch (_: Throwable) {
            }
        }
        content.addView(preview)
        activeVideoViews.add(preview)
        val playBtn = popupPillButton("▶  Play preview", false) {
            showFullScreenPlayer(Uri.fromFile(out))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(12) }
        }
        content.addView(playBtn)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val sizes = TextView(this).apply {
            text = "${FileUtils.formatSize(inputSize)}  →  ${FileUtils.formatSize(after)}"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
        }
        val saved = TextView(this).apply {
            if (isBigger) {
                text = "Bigger than original"
                setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
            } else {
                text = FileUtils.savedPercent(inputSize, after)
                setTextColor(getColor(R.color.femilaa_success))
            }
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val detail = TextView(this).apply {
            text = "CRF ${if (effectiveCrf > 0) effectiveCrf else quickCrf}  •  ${quickCodec.name}  •  ${quickRes.label}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(sizes)
        card.addView(saved)
        card.addView(detail)
        content.addView(card)
        // Pinned bottom row: Back (outline) / Save (filled pink),
        // equal weight, 52dp — same professional style everywhere.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        if (isBigger) {
            // (audit M-V1): a bigger file is never offered as a Save.
            val backBtn = popupPillButton("Back", false) {
                showCompressScreen(0)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
                )
            }
            bottom.addView(backBtn)
        } else {
            val backBtn = popupPillButton("Back", false) {
                showCompressScreen(0)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginEnd = dp(6) }
            }
            val saveBtn = popupPillButton("Save", true) {
                saveVideoAndShow(out, "Movies/Femilaa", "MP4", "video/mp4")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginStart = dp(6) }
            }
            bottom.addView(backBtn)
            bottom.addView(saveBtn)
        }
        content.addView(bottom)
    }

    // ---- Smart ----

    private fun runSmart(pv: ProgressViews, resultBox: LinearLayout, onResults: (() -> Unit)? = null) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        if (smartRunning) return
        smartRunning = true
        // V-H1: capture the run generation — if the user leaves
        // mid-Smart, no further spec may start and no result screen
        // or done notification may appear for the discarded run.
        val runGen = singleRunGeneration
        smartResults.clear()
        smartSelected = -1
        resultBox.removeAllViews()
        pv.result.text = ""
        // v0.1.245 (user 2026-12-02 18:45 IST): Smart progress in a
        // POPUP (not inline) + notification during compress. Same
        // popup style as Advanced (v0.1.206): white card, title,
        // progress bar, percentage, status. No Cancel button —
        // Smart has no cancel mechanism (user did not ask for one).
        // The inline pv.progress stays HIDDEN (the popup shows the
        // progress); pv.status still updates (it shows "Done" after
        // the popup dismisses). Notification is hidden in
        // finalizeResults, in every path.
        val smartDialog = AppTheme.dialog(this)
        smartDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        smartDialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        smartDialog.setCancelable(false)
        val smartOuter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val smartCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        smartCard.addView(TextView(this).apply {
            text = "Smart Compressing…"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        val smartStatus = TextView(this).apply {
            text = "Starting…"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        smartCard.addView(smartStatus)
        val smartBar = LinearProgressIndicator(this).apply {
            progress = 0
            setIndicatorColor(AppTheme.pick(pinkDark, 0xFFFF6FA5.toInt()))
            trackColor = AppTheme.progressTrack(0xFFF8BBD0.toInt())
            trackStopIndicatorSize = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        smartCard.addView(smartBar)
        val smartPct = TextView(this).apply {
            text = "0%"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        smartCard.addView(smartPct)
        // v0.1.248 (user 2026-12-02 19:13 IST): Cancel button in
        // the Smart popup — same pattern as Advanced (v0.1.236).
        // Stops the current encode + closes the popup; the runOne
        // chain checks smartCancelled and stops (no next version,
        // no results — a cancel is not a failure).
        var smartCancelled = false
        // Temp version files made so far, for cancel cleanup.
        val smartMadeFiles = mutableListOf<File>()
        fun cancelSmart(timeout: Boolean) {
            if (smartCancelled) return
            smartCancelled = true
            singleRunGeneration++
            try { smartDialog.dismiss() } catch (_: Throwable) { }
            hideSingleCompressNotification()
            try { VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
            try { VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
            for (f in smartMadeFiles) {
                try { f.delete() } catch (_: Throwable) { }
            }
            smartMadeFiles.clear()
            smartRunning = false
            if (timeout) {
                pv.status.text =
                    "Processing stopped — Android time limit reached. Please try again."
                toast("Processing stopped — Android time limit reached")
            }
        }
        val smartCancelBtn = popupPillButton("Cancel", false) {
            cancelSmart(timeout = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
        }
        smartCard.addView(smartCancelBtn)
        smartOuter.addView(smartCard)
        smartDialog.setContentView(smartOuter)
        smartDialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        smartDialog.show()
        activeCompressDialog = smartDialog
        showSingleCompressNotification("Compressing video… (Smart)") { timeout ->
            cancelSmart(timeout)
        }
        val durationMs = probeInfo?.durationMs ?: 0L
        val hasAudio = probeInfo?.hasAudio ?: true
        // DYNAMIC Smart (user 2026-11-28): up to 4 results, NO
        // upscale (Fix 9 restored — upscaling is not good), CRF
        // adapts to the input video (bitrate-based). The results
        // are the resolutions at/below the input (1080/720/480 for
        // a 1080p input; 720/480 for 720p; 480 for 480p; plus the
        // original resolution for odd heights like 640p). Each
        // resolution is tried at a standard CRF and a "Max" CRF;
        // up to 4 versions are shown (see finalizeResults).
        val durationSec = (durationMs / 1000.0).coerceAtLeast(1.0)
        val inputBitrateKbps = (inputSize * 8.0 / 1000.0) / durationSec
        val crfShift = if (inputBitrateKbps < 1000) 3 else 0
        // v0.1.356: resolution labels are SHORT-side caps
        // (720x1280 portrait is 720p, not 1080p). The ladder
        // used height, so portrait 720x1280 got a wasted
        // "1080p" encode at the same 720x1280 size as "720p".
        val inputW = probeInfo?.width ?: 0
        val inputH = probeInfo?.height ?: 0
        val inputShort = if (inputW > 0 && inputH > 0) {
            minOf(inputW, inputH)
        } else inputH
        val specs = mutableListOf<Triple<String, Int, VideoCompressor.Resolution>>()
        // Resolutions to try. Smart runs EXACTLY as many encodes
        // as results shown (max 4) — the user (2026-11-28) saw
        // "(1/8)" for a 720x1600 video: 2 CRFs x 4 resolutions
        // (1080/720/480 + ORIGINAL 1600p) = 8 encodes, but only 4
        // results are displayed. The 4 extra encodes were wasted
        // work and waiting time.
        data class SmartRes(val label: String, val height: Int, val baseCrf: Int, val res: VideoCompressor.Resolution)
        val resList = mutableListOf<SmartRes>()
        fun addResEntry(label: String, height: Int, baseCrf: Int, res: VideoCompressor.Resolution) {
            if (inputShort <= 0 || height <= inputShort) {
                resList.add(SmartRes(label, height, baseCrf, res))
            }
        }
        if (inputShort <= 0) {
            // v0.1.260 (audit H4): probe failed — the input height is
            // unknown, so the no-upscale guard (height <= inputH) can't
            // tell a downscale from an upscale, and the 1080/720/480
            // ladder would upscale a small video (wasted encodes, all
            // filtered as bigger, possibly no results at all). Try ONLY
            // the original resolution — it never upscales, so a result
            // is possible if the video can shrink at all.
            resList.add(SmartRes("Original", 0, 28 + crfShift, VideoCompressor.Resolution.ORIGINAL))
        } else {
            addResEntry("1080p", 1080, 23 + crfShift, VideoCompressor.Resolution.P1080)
            addResEntry("720p", 720, 26 + crfShift, VideoCompressor.Resolution.P720)
            addResEntry("480p", 480, 28 + crfShift, VideoCompressor.Resolution.P480)
            if (resList.size < 2 && inputShort > 480 && inputShort != 720 && inputShort != 1080) {
                // Odd height (e.g. 640p portrait video): also try the
                // ORIGINAL resolution, so Smart has more than one
                // resolution to offer — but ONLY when the ladder gives
                // fewer than 2 resolutions (user 2026-11-28: only 1
                // result showed for a 360x640 video). For a tall video
                // (e.g. 720x1600) the ladder already gives 3, so
                // ORIGINAL would only add 2 wasted encodes.
                resList.add(SmartRes("${inputShort}p", inputShort, 26 + crfShift, VideoCompressor.Resolution.ORIGINAL))
            }
        }
        if (resList.isEmpty()) {
            // Input below 480p: compress at the original resolution.
            resList.add(SmartRes("${inputShort}p", inputShort, 28 + crfShift, VideoCompressor.Resolution.ORIGINAL))
        }
        // Specs: std CRF for each resolution (highest first), then
        // Max CRF for the SMALLEST resolutions first, until 4 total.
        // So the status shows at most "(1/4)" and every encode
        // produces a result that is actually displayed.
        val sortedRes = resList.sortedByDescending { it.height }
        for ((label, _, baseCrf, res) in sortedRes) {
            specs.add(Triple(label, baseCrf, res))
        }
        val maxToAdd = 4 - specs.size
        if (maxToAdd > 0) {
            for ((label, _, baseCrf, res) in resList.sortedBy { it.height }.take(maxToAdd)) {
                specs.add(Triple("$label Max", minOf(baseCrf + 5, 34), res))
            }
        }
        val made = mutableListOf<Triple<String, File, Long>>()
        // A version that comes out BIGGER than the original is not
        // a compression — it is filtered out, never shown (user
        // 2026-11-28: a "2% larger" Smart result is poor).
        var anyTooBig = false
        // V-M3: the last single-encode failure, surfaced in the
        // empty-results status instead of being swallowed.
        var lastSmartFailure = ""
        fun finalizeResults() {
            // V-H1: the user left mid-Smart — no results screen, no
            // done notification for a discarded run.
            if (runGen != singleRunGeneration) {
                smartRunning = false
                try { smartDialog.dismiss() } catch (_: Throwable) { }
                hideSingleCompressNotification()
                return
            }
            smartRunning = false
            // v0.1.245: dismiss the Smart popup + hide the
            // notification (every path — results, empty, or fail).
            try { smartDialog.dismiss() } catch (_: Throwable) { }
            hideSingleCompressNotification()
            pv.progress.visibility = View.GONE
            for ((label, file, size) in made) {
                val savedPct = if (inputSize > 0) ((1.0 - size.toDouble() / inputSize.toDouble()) * 100.0).toInt() else 0
                smartResults.add(SmartResult(label, file, size, savedPct, false))
            }
            // Results: one per resolution first (the best per
            // resolution — std if it saves >= 15%, else smallest),
            // then the Max variants (smallest first) to fill up to
            // 4 total. The user (2026-11-28) saw Smart run several
            // versions but only 1 displayed for a low-res video —
            // Smart must show the options it actually made, not
            // hide them behind a one-per-resolution dedup.
            // Sorted by resolution, highest first.
            val byRes = smartResults.groupBy { it.label.removeSuffix(" Max") }
            val picked = mutableListOf<SmartResult>()
            for ((_, versions) in byRes) {
                val std = versions.firstOrNull { !it.label.endsWith(" Max") }
                val best = if (std != null && std.savedPct >= 15) std
                else versions.minByOrNull { it.size }
                if (best != null) picked.add(best)
            }
            fun resHeight(label: String): Int {
                return label.removeSuffix(" Max").removeSuffix("p").toIntOrNull() ?: 0
            }
            val remaining = smartResults.filter { it !in picked }.sortedBy { it.size }
            val all = (picked + remaining).sortedWith(
                compareByDescending<SmartResult> { resHeight(it.label) }
                    .thenByDescending { it.size }
            )
            smartResults = all.take(4).toMutableList()
            if (smartResults.isEmpty()) {
                pv.status.text = when {
                    anyTooBig -> "Already optimized — this video is already as small as it gets"
                    lastSmartFailure.isNotBlank() -> "Failed — couldn't make any version: ${lastSmartFailure.take(120)}"
                    else -> "Failed — couldn't make any version"
                }
                return
            }
            notifyEncodeDoneIfBackground("Compress complete", "Tap to view your results")
            // Default selection follows the user's priority
            // (v0.1.201): Best Quality = highest resolution (the
            // results are sorted by resolution, highest first);
            // Balanced = highest resolution that saves at least
            // 40%, else the smallest file; Smallest Size = the
            // smallest file. The user can still tap any result.
            var bestIdx = -1
            when (smartPriority) {
                0 -> bestIdx = 0
                2 -> {
                    var smallest = Long.MAX_VALUE
                    for (i in smartResults.indices) {
                        if (smartResults[i].size < smallest) {
                            smallest = smartResults[i].size
                            bestIdx = i
                        }
                    }
                }
                else -> {
                    for (i in smartResults.indices) {
                        if (smartResults[i].savedPct >= 40) {
                            bestIdx = i
                            break
                        }
                    }
                    if (bestIdx < 0) {
                        var smallest = Long.MAX_VALUE
                        for (i in smartResults.indices) {
                            if (smartResults[i].size < smallest) {
                                smallest = smartResults[i].size
                                bestIdx = i
                            }
                        }
                    }
                }
            }
            smartResults = smartResults.mapIndexed { i, r ->
                r.copy(isBest = i == bestIdx)
            }.toMutableList()
            smartSelected = bestIdx
            pv.status.text = "Done — ${smartResults.size} versions ready"
            showSmartResults(pv, resultBox)
            // Results are on screen — hide the info section so
            // the 4 results get the full screen, clear like the
            // 37044.mp4 screenshot (user 2026-11-28).
            onResults?.invoke()
        }
        fun runOne(index: Int) {
            // v0.1.248: user cancelled via the Smart popup Cancel
            // button — stop the chain (no next version, no results).
            // The popup is already dismissed and the notification
            // hidden by the Cancel button. V-H1: the same stop
            // applies when the user LEFT (generation changed).
            if (smartCancelled || runGen != singleRunGeneration) {
                smartRunning = false
                // The chain stops here, so finalizeResults never
                // runs — dismiss the progress popup now, or it
                // would sit over the menu with no run behind it.
                try { smartDialog.dismiss() } catch (_: Throwable) { }
                hideSingleCompressNotification()
                return
            }
            if (index >= specs.size) {
                finalizeResults()
                return
            }
            val spec = specs[index]
            val label = spec.first
            val crf = spec.second
            val res = spec.third
            pv.status.text = "Making $label version… (${index + 1}/${specs.size})"
            // v0.1.245: also update the Smart popup status.
            smartStatus.text = "Making $label version… (${index + 1}/${specs.size})"
            smartBar.progress = 0
            smartPct.text = "0%"
            val out = protectResult(File(cacheDir, "femilaa_smart_${label}_${System.currentTimeMillis()}.mp4"))
            // (audit M-V5): "medium", like Quick / Advanced — NOT
            // Presets.VIDEO_PRESET ("fast"). "fast" made an
            // already-compressed video BIGGER (11.7 MB → 12.0 MB,
            // see VideoCompressor.buildCommand). Presets.VIDEO_PRESET
            // is shared (Convert default), so it is NOT changed —
            // Smart just passes "medium" explicitly here.
            val argv = VideoCompressor.buildCommand(
                input.absolutePath, out.absolutePath, crf,
                VideoCompressor.Codec.H264, "medium", hasAudio, res
            )
            // runWithProbe (v0.1.350): probes dims so an
            // odd-dimension input gets the even-rounding filter;
            // duration/audio handling is the same probe result.
            VideoToolsEngine.runWithProbe(
                argv, false,
                { p ->
                    runOnUiThread {
                        // V-M2: -1 = probe failed, no duration.
                        updateProgressViews(smartBar, smartPct, p)
                        updateProgressViews(pv.progress, null, p)
                        if (p >= 0) SingleCompressService.updateProgress(p)
                    }
                },
                onDone = { ok, msg ->
                    runOnUiThread {
                        // v0.1.248: user cancelled — stop here (no
                        // partial result, no next version). runOne's
                        // top check also guards the chain. V-H1: the
                        // user leaving stops the chain the same way.
                        // (v0.1.277 V-M1): the generation check is
                        // already first here — but the stale branch
                        // must NOT hide the shared notification: a
                        // NEW run (e.g. Quick) may have started
                        // after the user left/cancelled Smart, and
                        // this stale callback would kill ITS
                        // notification. Both entry paths already hid
                        // it (Cancel button / dismissToolOverlay),
                        // so dropping the hide loses nothing.
                        // smartRunning=false stays: it is this run's
                        // own flag, and a later Smart run needs it
                        // cleared. Dismissing this run's OWN dialog
                        // stays (a different Dialog instance).
                        if (smartCancelled || runGen != singleRunGeneration) {
                            smartRunning = false
                            // Same as the runOne top check: the
                            // chain stops here, so dismiss the
                            // progress popup now (the Cancel button
                            // already did this on its own path — the
                            // dismiss here is a safe repeat).
                            try { smartDialog.dismiss() } catch (_: Throwable) { }
                            if (smartCancelled) {
                                try { out.delete() } catch (_: Throwable) { }
                            }
                            return@runOnUiThread
                        }
                        if (ok && out.exists() && out.length() > 0) {
                            if (inputSize <= 0 || out.length() < inputSize) {
                                made.add(Triple(label, out, out.length()))
                                smartMadeFiles.add(out)
                            } else {
                                // Bigger than the original — not a
                                // compression, drop it (v0.1.201).
                                anyTooBig = true
                                try {
                                    out.delete()
                                } catch (_: Throwable) {
                                }
                            }
                        } else {
                            // V-M3: remember why this version failed.
                            if (!ok) lastSmartFailure = msg
                            try {
                                out.delete()
                            } catch (_: Throwable) {
                            }
                        }
                        runOne(index + 1)
                    }
                }
            )
        }
        runOne(0)
    }

    private fun showSmartResults(pv: ProgressViews, resultBox: LinearLayout) {
        resultBox.removeAllViews()
        val rows = mutableListOf<LinearLayout>()
        for ((i, r) in smartResults.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            setSmartRowSelected(row, i == smartSelected)
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val label = TextView(this).apply {
                text = "${r.label}  •  ${FileUtils.formatSize(r.size)}"
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.femilaa_text))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            top.addView(label)
            // v0.1.252 (user 2026-12-03 17:11 IST): NO tick symbol
            // on the selected card — the pink background + border
            // already show the selection. The check TextView is gone.
            row.addView(top)
            val bottom = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            val saved = TextView(this).apply {
                // (audit L-V3): the old "% larger" branch is gone —
                // it was unreachable. A Smart row only exists when
                // its file is SMALLER than the input (runSmart drops
                // bigger results), and savedPct is 0 when the input
                // size is unknown — so it is never negative here.
                text = "${r.savedPct}% smaller"
                textSize = 13f
                setTextColor(getColor(R.color.femilaa_success))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val play = popupPillButton("▶ Play", false) {
                showFullScreenPlayer(Uri.fromFile(r.file))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(96), dp(36))
            }
            bottom.addView(saved)
            bottom.addView(play)
            // v0.1.254 (user 2026-12-03 17:59 IST): NO centering
            // spacer — the user only ever asked to remove the tick.
            // "Antha place laye Top Buttom la center okk" — the Play
            // button stays at the RIGHT end, vertically centered in
            // the row (top-bottom center), exactly as before. The
            // v0.1.252 spacer that pushed it to the horizontal
            // center was a misread of "Center" and is reverted here.
            row.addView(bottom)
            row.setOnClickListener {
                smartSelected = i
                for ((j, rr) in rows.withIndex()) {
                    setSmartRowSelected(rr, j == smartSelected)
                }
            }
            rows.add(row)
            resultBox.addView(row)
        }
        // v0.1.198 Fix 5: "Save selected" is the BOTTOM button
        // (created in showSmartScreen) — show it now that results
        // exist. No "Done" button; the X in the header closes it.
        // v0.1.252: hide "Analyze & Compress" once results exist
        // (user: "Result shows apram... Analyze and Compress
        // Button not good press pana again start aaguthu") — after
        // results only "Save selected" stays, so a tap can never
        // restart the analysis by accident.
        smartSaveBtn?.visibility = View.VISIBLE
        smartAnalyzeBtn?.visibility = View.GONE
    }

    private fun setSmartRowSelected(row: LinearLayout, selected: Boolean) {
        row.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            if (selected) {
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            } else {
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
        }
    }

    // ---- Advanced ----

    // ------------------------------------------------------------------
    // Advanced — v0.1.204 redesign (user 2026-11-30, mockup
    // advanced-redesign-mockup-v3): grouped white cards (QUALITY /
    // VIDEO / AUDIO / OUTPUT), no top tabs, Mode as CRF / OR /
    // Bitrate cards (popups with smart guidance), result on a NEW
    // screen with preview + Save (no auto-save).
    // ------------------------------------------------------------------

    /** A grouped white card for the Advanced screen: white rounded
     *  background, 1dp light border, grey caps title on top. */
    private fun advancedCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
                setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
            }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        // v0.1.207: title indented to align with the picker-box
        // labels inside (box padding 14dp) — perfect alignment.
        card.addView(TextView(this).apply {
            text = title
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(14) }
        })
        return card
    }

    /** Bold label inside an Advanced card. */
    private fun advancedLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
    }

    /** Background for an Advanced Mode card: pink when selected,
     *  white with a pink border when not. */
    private fun modeCardBg(selected: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            if (selected) setColor(AppTheme.bg(pinkDark))
            else {
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
        }
    }

    private fun buildAdvancedOptions(
        optionsBox: LinearLayout,
        actionBox: LinearLayout,
        pv: ProgressViews,
        resultBox: LinearLayout
    ) {
        // ---------- QUALITY card ----------
        val qualityCard = advancedCard("QUALITY")
        qualityCard.addView(advancedLabel("Mode  —  pick one"))
        // Mode row: [CRF card] (OR badge) [Bitrate card]. Only
        // ONE is active at a time (advUseBitrate).
        // v0.1.207: mode cards match the picker-box style — small
        // label on top, bold value below, subtitle last. The value
        // is the hero (18sp bold), so CRF / Bitrate read correctly.
        val crfTitle = TextView(this).apply {
            text = "CRF"
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val crfValue = TextView(this).apply {
            text = advCrf.toString()
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        val crfSub = TextView(this).apply {
            text = "Best quality"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        val crfCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            isClickable = true
            isFocusable = true
        }
        crfCard.addView(crfTitle)
        crfCard.addView(crfValue)
        crfCard.addView(crfSub)
        // Bitrate card (same stacked shape as CRF).
        val brTitle = TextView(this).apply {
            text = "Bitrate"
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val brValue = TextView(this).apply {
            // v0.1.213: "- Mbps" until the user enters a bitrate.
            text = if (advBitrateEntered) "${formatMbps(advBitrateMbps)} Mbps" else "- Mbps"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        val brSub = TextView(this).apply {
            text = "Exact target size"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        val bitrateCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            isClickable = true
            isFocusable = true
        }
        bitrateCard.addView(brTitle)
        bitrateCard.addView(brValue)
        bitrateCard.addView(brSub)
        // Circular OR badge between the two cards.
        val orBadge = TextView(this).apply {
            text = "OR"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(2), AppTheme.border(pinkDark))
            }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            }
        }
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        modeRow.addView(crfCard)
        modeRow.addView(orBadge)
        modeRow.addView(bitrateCard)
        qualityCard.addView(modeRow)
        optionsBox.addView(qualityCard)
        // Refresh the two mode cards (background + text colours +
        // values) from the current state.
        fun refreshModeCards() {
            crfCard.background = modeCardBg(!advUseBitrate)
            bitrateCard.background = modeCardBg(advUseBitrate)
            val onPink = Color.WHITE
            val subPink = Color.parseColor("#FFDCE8")
            // Label + subtitle are soft (subPink on pink, grey on
            // white); the value is the hero (white on pink, dark
            // on white).
            crfTitle.setTextColor(if (advUseBitrate) getColor(R.color.femilaa_text_secondary) else AppTheme.text(subPink))
            crfValue.setTextColor(if (advUseBitrate) getColor(R.color.femilaa_text) else AppTheme.text(onPink))
            crfSub.setTextColor(if (advUseBitrate) getColor(R.color.femilaa_text_secondary) else AppTheme.text(subPink))
            brTitle.setTextColor(if (advUseBitrate) AppTheme.text(subPink) else getColor(R.color.femilaa_text_secondary))
            brValue.setTextColor(if (advUseBitrate) AppTheme.text(onPink) else getColor(R.color.femilaa_text))
            brSub.setTextColor(if (advUseBitrate) AppTheme.text(subPink) else getColor(R.color.femilaa_text_secondary))
            crfValue.text = advCrf.toString()
            // v0.1.213: "- Mbps" until the user enters a bitrate.
            brValue.text = if (advBitrateEntered) "${formatMbps(advBitrateMbps)} Mbps" else "- Mbps"
        }
        refreshModeCards()
        crfCard.setOnClickListener { showCrfPopup { refreshModeCards() } }
        bitrateCard.setOnClickListener { showBitratePopup { refreshModeCards() } }

        // Value labels for the v0.1.206 picker boxes.
        fun resLabel(): String = resolutionOpts().firstOrNull { it.second == advRes }?.first ?: "Original"
        fun fpsLabel(): String = if (advFps == 0) "Original" else advFps.toString()
        fun codecLabel(): String = if (advCodec == VideoCompressor.Codec.H264) "H.264" else "H.265"
        fun audioLabel(): String = if (!advAudioKeep) "No audio" else if (advAudioChannels == 1) "Mono" else "Stereo"
        fun audioFmtLabel(): String = if (advAudioFormat == "opus") "Opus" else "AAC"
        fun enhanceLabel(): String = if (advDenoise) "Denoise" else if (advSharpen) "Sharpen" else "Off"
        // Clean display name for an encoding preset (v0.1.207):
        // the engine uses the raw value ("veryslow"), the UI shows
        // the friendly name ("Ultra Slow").
        fun presetLabel(preset: String): String = when (preset) {
            "veryslow" -> "Ultra Slow"
            "slow" -> "Slow"
            "medium" -> "Medium"
            "fast" -> "Fast"
            "ultrafast" -> "Ultra Fast"
            else -> preset
        }

        // ---------- VIDEO card (v0.1.206): split two-column popup
        // pickers — no always-visible chips, screen fits no scroll.
        val videoCard = advancedCard("VIDEO")
        val resBox = pickerBox("Resolution", resLabel()) { valueTv ->
            showResolutionPopup { valueTv.text = resLabel() }
        }
        val fpsBox = pickerBox("Frame Rate", fpsLabel()) { valueTv ->
            val fpsOpts = listOf("Original" to 0, "120" to 120, "90" to 90, "60" to 60, "30" to 30, "24" to 24)
            showPickerPopup("Frame Rate", "Original keeps the video's own frame rate.", fpsOpts.map { it.first }, fpsOpts.indexOfFirst { it.second == advFps }) { i ->
                val picked = fpsOpts[i].second
                val origFps = probeInfo?.fps ?: 0
                if (picked > 0 && origFps > 0 && picked > origFps) {
                    // Picked above the native rate — inform + auto
                    // switch to Original (v0.1.207, user 18:37).
                    advFps = 0
                    valueTv.text = fpsLabel()
                    showUpscaleDialog(
                        "Higher frame rate?",
                        "This video is ${origFps}fps. ${picked}fps won't make it smoother — it only duplicates frames and makes a bigger file. Kept Original."
                    )
                } else {
                    advFps = picked
                    valueTv.text = fpsLabel()
                }
            }
        }
        videoCard.addView(pickerRow(resBox, fpsBox))
        val fmtBox = pickerBox("Format", advFormat.uppercase()) { valueTv ->
            val fmtOpts = listOf("MP4", "MKV", "MOV")
            // v0.1.207: explain each format + its size (user
            // 2026-11-30) — fills the popup, no confusion.
            val fmtDescs = listOf(
                "Smallest size, works everywhere — phones, YouTube, WhatsApp, all players.",
                "Same size as MP4, keeps subtitles — but some phones won't play it.",
                "A bit bigger file — best for iPhone, Mac, and video editing."
            )
            showPickerPopup("Video Format", null, fmtOpts, fmtOpts.indexOf(advFormat.uppercase()), descriptions = fmtDescs) { i ->
                advFormat = fmtOpts[i].lowercase()
                valueTv.text = advFormat.uppercase()
            }
        }
        val codecBox = pickerBox("Codec", codecLabel()) { valueTv ->
            val h265Ok = VideoCompressor.isPlaybackSupported("video/hevc")
            val codecOpts = listOf("H.264", if (h265Ok) "H.265" else "H.265 (not supported)")
            // v0.1.211 (user 2026-11-30 20:35 IST, screenshot
            // 37365_18_673b.jpg): Codec gets the SAME instruction-box
            // treatment as Encoding Preset (v0.1.209) — tap an option
            // to select it (pink) and show ITS instruction in the
            // bordered box below; Back/Done side-by-side (both match:
            // white + pink outline + pink text), Cancel GONE. This
            // also kills the big empty middle (2 options in a 320dp
            // ScrollView). Scope: Codec ONLY — do not touch other
            // pickers.
            val codecDescs = listOf(
                "Best compatibility — plays on all phones. Standard file size, reliable quality.",
                "Smaller file, same quality. May not play on older phones."
            )
            showPickerPopup("Codec", "H.265 makes smaller files but may not play on older phones.", codecOpts, if (advCodec == VideoCompressor.Codec.H265) 1 else 0, descriptions = codecDescs, expandable = true) { i ->
                advCodec = if (i == 1) VideoCompressor.Codec.H265 else VideoCompressor.Codec.H264
                valueTv.text = codecLabel()
            }
        }
        videoCard.addView(pickerRow(fmtBox, codecBox))
        optionsBox.addView(videoCard)

        // ---------- AUDIO card (v0.1.206): split two-column popup pickers.
        val audioCard = advancedCard("AUDIO")
        // v0.1.213 (user 2026-12-01 07:13 IST, screenshot
        // 37387_22_5945.jpg): "Audio la No audio kotutha.. Format
        // la audio format choose option vara kootathu" — when Audio
        // is "No audio", the Audio Format picker must NOT appear
        // (there is no audio to format). So Audio Format is HIDDEN
        // (GONE — the Audio box expands to full width) when
        // advAudioKeep is false, and shown again for Mono/Stereo.
        // audioFmtBox is created FIRST so the Audio picker's onPick
        // can toggle its visibility.
        val audioFmtBox = pickerBox("Audio Format", audioFmtLabel()) { valueTv ->
            val audioFmtOpts = listOf("AAC", "Opus")
            // v0.1.207: clean small instruction per format (user
            // 2026-11-30) — fills the popup, no confusion.
            val audioFmtDescs = listOf(
                "Works everywhere — the standard audio for MP4 videos.",
                "Smaller file, same quality — best for voice and music."
            )
            showPickerPopup("Audio Format", null, audioFmtOpts, if (advAudioFormat == "opus") 1 else 0, descriptions = audioFmtDescs) { i ->
                advAudioFormat = if (i == 1) "opus" else "aac"
                valueTv.text = audioFmtLabel()
            }
        }
        val audioBox = pickerBox("Audio", audioLabel()) { valueTv ->
            val audioOpts = listOf("Mono", "Stereo", "No audio")
            // v0.1.207: explain each option (user 2026-11-30) —
            // fills the popup, no confusion.
            val audioDescs = listOf(
                "One channel — smaller file, fine for voice.",
                "Two channels — normal sound, best for music and videos.",
                "Removes the audio completely — smallest file."
            )
            val sel = if (!advAudioKeep) 2 else if (advAudioChannels == 1) 0 else 1
            showPickerPopup("Audio", null, audioOpts, sel, descriptions = audioDescs) { i ->
                when (i) {
                    0 -> { advAudioChannels = 1; advAudioKeep = true }
                    1 -> { advAudioChannels = 2; advAudioKeep = true }
                    else -> { advAudioKeep = false }
                }
                // v0.1.213: No audio -> hide Audio Format; Mono/Stereo
                // -> show it again.
                audioFmtBox.visibility = if (advAudioKeep) View.VISIBLE else View.GONE
                valueTv.text = audioLabel()
            }
        }
        // v0.1.213: initial state — hide Audio Format if the video
        // has no audio kept (advAudioKeep false).
        audioFmtBox.visibility = if (advAudioKeep) View.VISIBLE else View.GONE
        audioCard.addView(pickerRow(audioBox, audioFmtBox))
        optionsBox.addView(audioCard)

        // ---------- OUTPUT card (v0.1.206): split two-column popup pickers.
        val outputCard = advancedCard("OUTPUT")
        val encodeBox = pickerBox("Encode", presetLabel(advPreset)) { valueTv ->
            // v0.1.207: slowest first (Ultra Slow at top), Best /
            // Worst tags, and a Quality + Time explanation under
            // each option (user 2026-11-30).
            val presetOpts = listOf("veryslow", "slow", "medium", "fast", "ultrafast")
            val presetDisplay = listOf(
                "Ultra Slow (Best)",
                "Slow",
                "Medium",
                "Fast",
                "Ultra Fast (Worst)"
            )
            val presetDescs = listOf(
                "Best quality, smallest file. Slowest — takes the most time.",
                "Great quality, small file. Takes more time than Medium.",
                "Balanced — good quality and reasonable speed.",
                "Quicker encode, slightly bigger file.",
                "Fastest encode — biggest file, lowest quality."
            )
            showPickerPopup("Encoding Preset", null, presetDisplay, presetOpts.indexOf(advPreset), descriptions = presetDescs, expandable = true) { i ->
                advPreset = presetOpts[i]
                valueTv.text = presetLabel(advPreset)
            }
        }
        val enhanceBox = pickerBox("Enhance", enhanceLabel()) { valueTv ->
            val enhanceOpts = listOf("Off", "Denoise", "Sharpen")
            // v0.1.207: explain each option under it (user
            // 2026-11-30) — fills the popup, no confusion.
            val enhanceDescs = listOf(
                "No enhancement — video stays as it is.",
                "Cleans grain and noise from low-light video.",
                "Makes edges crisper after compression."
            )
            val sel = if (advDenoise) 1 else if (advSharpen) 2 else 0
            showPickerPopup("Enhance", null, enhanceOpts, sel, descriptions = enhanceDescs) { i ->
                advDenoise = i == 1
                advSharpen = i == 2
                valueTv.text = enhanceLabel()
            }
        }
        outputCard.addView(pickerRow(encodeBox, enhanceBox))
        // v0.1.208: bottom preset hint REMOVED (user 2026-11-30
        // "Just Antha Instructions remove panu Bottom") — the
        // per-option descriptions inside the Encode popup already
        // explain each preset, so this line only ate space. Its
        // removal frees ~40dp for the perfect single-screen fit.
        optionsBox.addView(outputCard)

        val btn = actionButton("Compress") { runAdvanced(pv, resultBox) }
        // v0.1.208: tighter top margin (user 2026-11-30 — button
        // was hidden/cut off, screen scrolled a little). The
        // spacer + fillViewport pins it to the bottom; this makes
        // the content short enough to fit in one screen.
        (btn.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        actionBox.addView(btn)
    }

    /** CRF picker popup (Advanced redesign): a scrollable radio
     *  list 19–32 + a short description. Tapping a value picks
     *  CRF mode with that value. */
    private fun showCrfPopup(onDone: () -> Unit) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = "CRF"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        card.addView(TextView(this).apply {
            text = "Lower = better quality, bigger file. Higher = smaller file, lower quality."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        for (v in 19..32) {
            val row = TextView(this).apply {
                text = "CRF $v"
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            if (v == advCrf && !advUseBitrate) {
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    setColor(AppTheme.bg(pinkDark))
                }
                row.setTextColor(AppTheme.text(Color.WHITE))
            } else {
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                row.setTextColor(getColor(R.color.femilaa_text))
            }
            row.setOnClickListener {
                advCrf = v
                advUseBitrate = false
                onDone()
                dialog.dismiss()
            }
            listBox.addView(row)
        }
        // v0.1.216 (user 2026-12-01 09:30 IST, screenshot
        // 37411_0_3srt.jpg): "But still 32 hide aaguthu." The
        // v0.1.213 spacer fixed showPickerPopup, but the CRF popup
        // is a SEPARATE function (showCrfPopup) with its own
        // 320dp ScrollView and NO spacer — that is why CRF 32 was
        // still cut off. A 24dp bottom spacer below the last
        // option (CRF 32) gives it room to be fully visible when
        // scrolled to the bottom. CRF ONLY.
        listBox.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24)
            )
        })
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(320)
            )
        }
        scroll.addView(listBox)
        card.addView(scroll)
        card.addView(popupPillButton("Cancel", false) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
        })
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
        // v0.1.216: open the popup already scrolled to the
        // SELECTED CRF value, so the user sees their current
        // choice at once instead of hunting for it at the bottom
        // of a 14-option list. (CRF 32 is the last option, so
        // without this it starts hidden below the fold.)
        scroll.post {
            try {
                val idx = (advCrf - 19).coerceIn(0, 13)
                val rowTop = listBox.getChildAt(idx)?.top ?: 0
                scroll.scrollTo(0, rowTop)
            } catch (_: Throwable) {
            }
        }
    }

    /** Resolution picker popup (Advanced only, user 2026-11-30):
     *  the 9 resolutions as a scrollable list — NOT always visible
     *  on the Advanced screen. Tapping a value picks it. */
    private fun showResolutionPopup(onDone: () -> Unit) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = "Resolution"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        card.addView(TextView(this).apply {
            text = "Smaller resolution = smaller file. Original keeps the video's own size."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        for ((label, res) in resolutionOpts()) {
            val row = TextView(this).apply {
                text = label
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            if (res == advRes) {
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    setColor(AppTheme.bg(pinkDark))
                }
                row.setTextColor(AppTheme.text(Color.WHITE))
            } else {
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                row.setTextColor(getColor(R.color.femilaa_text))
            }
            row.setOnClickListener {
                val pickedH = label.removeSuffix("p").toIntOrNull() ?: 0
                val nativeH = probeInfo?.height ?: 0
                val nativeW = probeInfo?.width ?: 0
                // v0.1.356: caps are short-side — 1080p on a
                // 720x1280 portrait video downscales nothing.
                val nativeShort = if (nativeW > 0 && nativeH > 0) {
                    minOf(nativeW, nativeH)
                } else nativeH
                if (pickedH > 0 && nativeShort > 0 && pickedH > nativeShort) {
                    // Picked above the native resolution — inform +
                    // auto switch to Original (v0.1.207, user 18:37).
                    advRes = VideoCompressor.Resolution.ORIGINAL
                    onDone()
                    dialog.dismiss()
                    showUpscaleDialog(
                        "Higher resolution?",
                        "This video is ${nativeW}×${nativeH}. $label won't make it sharper — it only upscales and makes a bigger file. Kept the original size."
                    )
                } else {
                    advRes = res
                    onDone()
                    dialog.dismiss()
                }
            }
            listBox.addView(row)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(320)
            )
        }
        scroll.addView(listBox)
        card.addView(scroll)
        card.addView(popupPillButton("Cancel", false) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
        })
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** Generic popup list picker (v0.1.206): title + optional
     *  description + scrollable list of options. Tapping an option
     *  calls onPick(index) and dismisses. Modeled on showCrfPopup. */
    private fun showPickerPopup(
        title: String,
        description: String?,
        options: List<String>,
        selectedIdx: Int,
        descriptions: List<String>? = null,
        expandable: Boolean = false,
        onPick: (Int) -> Unit
    ) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        if (description != null) {
            card.addView(TextView(this).apply {
                text = description
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
        }
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        // v0.1.209 — expandable is ONLY for Encoding Preset (user:
        // "Na ihdu matu tha change pana sonen", "nee ella menus um
        // change panita"). Other pickers use the v0.1.207 else-branch.
        if (expandable) {
            // v0.1.209 (user 2026-11-30, screenshot 37336_12_y06h.jpg):
            // Encoding Preset in the OLD style — simple pill list, all
            // options visible. Below, in the empty space, a BOX shows the
            // instructions for the tapped/selected option. Tap an option
            // to select it and the box updates; Done confirms.
            var currentSelected = selectedIdx
            val optionRows = mutableListOf<TextView>()

            // Instruction box (below the options, in the empty space).
            val infoBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(AppTheme.bg(Color.parseColor("#FFF3F6")))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#F8BBD0")))
                }
                setPadding(dp(16), dp(12), dp(16), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            val infoText = TextView(this).apply {
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.femilaa_text_secondary))
            }
            infoBox.addView(infoText)

            fun refreshExpandable() {
                for (j in options.indices) {
                    val row = optionRows[j]
                    if (j == currentSelected) {
                        row.background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(20).toFloat()
                            setColor(AppTheme.bg(pinkDark))
                        }
                        row.setTextColor(AppTheme.text(Color.WHITE))
                    } else {
                        row.background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(20).toFloat()
                            setColor(AppTheme.bg(Color.WHITE))
                            setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
                            setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                        }
                        row.setTextColor(getColor(R.color.femilaa_text))
                    }
                }
                infoText.text = descriptions?.getOrNull(currentSelected) ?: ""
            }

            for ((i, opt) in options.withIndex()) {
                val row = TextView(this).apply {
                    text = opt
                    textSize = 16f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                row.setOnClickListener {
                    currentSelected = i
                    refreshExpandable()
                }
                listBox.addView(row)
                optionRows.add(row)
            }
            refreshExpandable()
            card.addView(listBox)
            card.addView(infoBox)
            // v0.1.209 (user 2026-11-30): side-by-side buttons —
            // "Or left la back Button, Right la done button kotu".
            // Left: Back (white + pink outline, closes without change).
            // Right: Done (v0.1.210 — matches Back exactly: white +
            // pink outline, pink text; NOT black. User 2026-11-30:
            // "Done ku Black vendam, Same as Back mariyae venum",
            // superseding the earlier "Black venam").
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(16) }
            }
            val backBtn = TextView(this).apply {
                text = "Back"
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(pinkDark))
                }
                setTextColor(AppTheme.text(pinkDark))
                setOnClickListener { dialog.dismiss() }
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    marginEnd = dp(6)
                }
            }
            // v0.1.210 (user 2026-11-30, phone test of v0.1.209):
            // "Done ku Black vendam, Same as Back mariyae venum" —
            // Done is NOT black; it matches Back exactly (white fill,
            // pink outline, pink text). The earlier "Black venam"
            // (2026-11-30 19:53) is superseded by this.
            val doneBtn = TextView(this).apply {
                text = "Done"
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(pinkDark))
                }
                setTextColor(AppTheme.text(pinkDark))
                setOnClickListener {
                    onPick(currentSelected)
                    dialog.dismiss()
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    marginStart = dp(6)
                }
            }
            btnRow.addView(backBtn)
            btnRow.addView(doneBtn)
            card.addView(btnRow)
        } else {
            // v0.1.207 style — descriptions under each option,
            // 1-tap pick-and-close, fixed 320dp ScrollView, Cancel.
            for ((i, opt) in options.withIndex()) {
                val row = TextView(this).apply {
                    text = opt
                    textSize = 16f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                if (i == selectedIdx) {
                    row.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(20).toFloat()
                        setColor(AppTheme.bg(pinkDark))
                    }
                    row.setTextColor(AppTheme.text(Color.WHITE))
                } else {
                    row.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(20).toFloat()
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                    row.setTextColor(getColor(R.color.femilaa_text))
                }
                row.setOnClickListener {
                    onPick(i)
                    dialog.dismiss()
                }
                listBox.addView(row)
                val desc = descriptions?.getOrNull(i)
                if (!desc.isNullOrEmpty()) {
                    listBox.addView(TextView(this).apply {
                        text = desc
                        textSize = 13f
                        gravity = Gravity.CENTER
                        setTextColor(getColor(R.color.femilaa_text_secondary))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(2); bottomMargin = dp(6) }
                    })
                }
            }
            // v0.1.213 (user 2026-12-01 07:09 IST, screenshot
            // 37385_20_38s9.jpg): "32 option scroll la hide" — the
            // last option (CRF 32) was cut off at the bottom of the
            // 320dp ScrollView. A small bottom spacer below the last
            // option gives it room to be fully visible when scrolled
            // to the bottom. Else-branch (ScrollView) ONLY — the
            // expandable branch (Encoding Preset, Codec) does not
            // scroll and is untouched.
            listBox.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
                )
            })
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(320)
                )
            }
            scroll.addView(listBox)
            card.addView(scroll)
            card.addView(popupPillButton("Cancel", false) {
                dialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
                ).apply { topMargin = dp(16) }
            })
        }
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** Upscale info (v0.1.207, revised user 2026-11-30 18:37):
     *  when the user picks an option ABOVE the video's own
     *  quality (fps, resolution), inform them and auto-switch to
     *  Original — no choice. The value is already Original when
     *  this shows; a single "OK" acknowledges it. */
    private fun showUpscaleDialog(
        title: String,
        message: String,
        onOk: () -> Unit = {}
    ) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        card.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        card.addView(popupPillButton("OK", true) {
            onOk()
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
        })
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** A premium half-width picker box (v0.1.206): small grey label
     *  on top, bold value + pink chevron below. Tapping opens a
     *  popup picker. The onClick lambda receives the value TextView
     *  so the caller can refresh it after a pick. */
    private fun pickerBox(label: String, value: String, onClick: (TextView) -> Unit): LinearLayout {
        val valueTv = TextView(this).apply {
            text = value
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true
            isFocusable = true
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        })
        val valueRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        valueRow.addView(valueTv)
        valueRow.addView(TextView(this).apply {
            text = "›"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
        })
        box.addView(valueRow)
        box.setOnClickListener { onClick(valueTv) }
        return box
    }

    /** A row of two half-width picker boxes with a gap between them. */
    private fun pickerRow(left: LinearLayout, right: LinearLayout): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        (left.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10)
        row.addView(left)
        row.addView(right)
        return row
    }

    /** Bitrate popup (Advanced redesign): value + SMART
     *  recommendation from the picked video + two-pass toggle.
     *  If the entered value is higher than the original bitrate,
     *  the first Apply tap only shows the warning; a second tap
     *  confirms it. */
    private fun showBitratePopup(onDone: () -> Unit) {
        val durationMs = probeInfo?.durationMs ?: 0L
        val durationSec = (durationMs / 1000.0).coerceAtLeast(1.0)
        val originalMbps = if (durationMs > 0) inputSize * 8.0 / 1_000_000.0 / durationSec else -1.0
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = "Bitrate"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        card.addView(TextView(this).apply {
            text = if (originalMbps > 0) {
                "Original: ${"%.2f".format(originalMbps)} Mbps\n" +
                    "Safe range: 0.1 – ${"%.2f".format(originalMbps)} Mbps — below the original to make it smaller."
            } else {
                "Original bitrate unknown — try 1–5 Mbps for a smaller file."
            }
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        val bitrateInput = EditText(this).apply {
            // v0.1.216 (user 2026-12-01 11:06 IST): "Bitrate la
            // Default a 8 iruku.. Apdi iruka kootathu, Max enavo
            // adhu irukanum." The field no longer defaults to 8.
            // If the user already entered a value, show it; else
            // pre-fill the ORIGINAL bitrate (the Max — anything
            // above it makes the file BIGGER), so the safe value
            // is what they see first. Fallback 8.0 only when the
            // original is unknown.
            setText(
                if (advBitrateEntered) formatMbps(advBitrateMbps)
                else if (originalMbps > 0) formatMbps(originalMbps)
                else formatMbps(advBitrateMbps)
            )
            // v0.1.216: "0.1 nu float value enter pana mudila."
            // TYPE_CLASS_NUMBER alone blocks the decimal point, so
            // "0.1" became "01" and "0.5" became "05". Adding
            // TYPE_NUMBER_FLAG_DECIMAL lets the user type decimals.
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 16f
            setTextColor(getColor(R.color.femilaa_text))
            background = inputBoxBackground()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        card.addView(bitrateInput)
        card.addView(TextView(this).apply {
            text = "Mbps"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        val warning = TextView(this).apply {
            text = if (originalMbps > 0) {
                "Higher than the original (${"%.2f".format(originalMbps)} Mbps) — the file will get BIGGER. Tap Apply again to use it anyway."
            } else ""
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(warning)
        // Two-pass toggle (lives ONLY here, not on the main screen).
        var twoPassOn = advTwoPass
        val twoPassChip = chip("Two-pass encoding", twoPassOn) {}
        twoPassChip.setOnClickListener {
            twoPassOn = !twoPassOn
            setChipSelected(twoPassChip, twoPassOn)
        }
        twoPassChip.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }
        card.addView(twoPassChip)
        card.addView(TextView(this).apply {
            text = "Two-pass: ~5–10% better quality at the same size, but takes about twice as long."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        var warned = false
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        btnRow.addView(popupPillButton("Cancel", false) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        })
        btnRow.addView(popupPillButton("Apply", true) {
            // v0.1.216: parse as Double (float values like 0.1
            // must work), clamp to 0.1–50 Mbps. The old
            // toIntOrNull()?.coerceIn(1, 50) ?: 8 rejected every
            // decimal — "0.1" parsed as null and fell back to 8.
            // Fallback is the original bitrate (the Max) when
            // known, else 8.0.
            val v = bitrateInput.text.toString().toDoubleOrNull()?.coerceIn(0.1, 50.0)
                ?: if (originalMbps > 0) originalMbps else 8.0
            if (originalMbps > 0 && v > originalMbps && !warned) {
                warned = true
                warning.visibility = View.VISIBLE
                return@popupPillButton
            }
            advBitrateMbps = v
            // v0.1.213: the user has now entered a bitrate, so the
            // Bitrate card shows the entered value from here on.
            advBitrateEntered = true
            advUseBitrate = true
            advTwoPass = twoPassOn
            onDone()
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(6) }
        })
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    /** Advanced result — NEW screen, NO direct save (v0.1.204
     *  redesign): video preview + Play preview + size card +
     *  Back / Save. Save saves (then the professional Saved
     *  popup); Back returns to the Advanced options with the
     *  same video and settings. */
    private fun showAdvancedResult(
        out: File, ext: String, mime: String,
        effCrf: Int, effUseBitrate: Boolean, allowOptimize: Boolean,
        onOptimize: (() -> Unit)? = null
    ) {
        val after = out.length()
        // v0.1.260 (audit H2): a bigger output is never presented as a
        // successful compression — it gets "Bigger than original" in
        // red + an Optimize button instead of Save.
        val isBigger = after >= inputSize
        // Fixed screen: flexible preview absorbs leftover height,
        // Back/Save row pinned to the bottom — no empty bottom.
        val content = newFixedToolOverlay("Result")
        val preview = ExoVideoView(this).apply {
            // Flexible preview (weight 1, min 180dp): tall screens
            // grow the preview instead of leaving dead space
            // below the Back/Save row. FIT aspect, never stretched.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
            minimumHeight = dp(180)
        }
        preview.setVideoURI(Uri.fromFile(out))
        // Tap the preview to play / pause in place (same as the
        // Cutter + Quick / Advanced header previews). Without
        // this the frame was static and tapping it did nothing,
        // so it looked broken half the time.
        preview.setOnClickListener {
            try {
                if (preview.isPlaying()) preview.pause() else preview.start()
            } catch (_: Throwable) {
            }
        }
        content.addView(preview)
        activeVideoViews.add(preview)
        val playBtn = popupPillButton("▶  Play preview", false) {
            showFullScreenPlayer(Uri.fromFile(out))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(12) }
        }
        content.addView(playBtn)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val sizes = TextView(this).apply {
            text = "${FileUtils.formatSize(inputSize)}  →  ${FileUtils.formatSize(after)}"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
        }
        val saved = TextView(this).apply {
            if (isBigger) {
                text = "Bigger than original"
                setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
            } else {
                text = FileUtils.savedPercent(inputSize, after)
                setTextColor(getColor(R.color.femilaa_success))
            }
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val modeText = if (effUseBitrate) "${formatMbps(advBitrateMbps)} Mbps" else "CRF $effCrf"
        val detail = TextView(this).apply {
            text = "$modeText  •  ${advCodec.name}  •  ${advRes.label}  •  ${ext.uppercase()}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(sizes)
        card.addView(saved)
        card.addView(detail)
        content.addView(card)
        // Pinned bottom row: Back (outline) / Save (filled pink),
        // equal weight, 52dp — same professional style everywhere.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        // v0.1.260 (audit H2): a bigger output is never offered as a
        // Save — it gets an Optimize button (one stronger re-encode at
        // CRF 38, shown immediately in the result screen). If Optimize
        // was already tried once and it is still bigger, Back only.
        if (isBigger && allowOptimize && onOptimize != null) {
            val backBtn = popupPillButton("Back", false) {
                showCompressScreen(2)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginEnd = dp(6) }
            }
            val optimizeBtn = popupPillButton("Optimize", true) {
                onOptimize()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginStart = dp(6) }
            }
            bottom.addView(backBtn)
            bottom.addView(optimizeBtn)
        } else if (isBigger) {
            val backBtn = popupPillButton("Back", false) {
                showCompressScreen(2)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
                )
            }
            bottom.addView(backBtn)
        } else {
            val backBtn = popupPillButton("Back", false) {
                showCompressScreen(2)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginEnd = dp(6) }
            }
            val saveBtn = popupPillButton("Save", true) {
                saveVideoAndShow(out, "Movies/Femilaa", ext.uppercase(), mime)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginStart = dp(6) }
            }
            bottom.addView(backBtn)
            bottom.addView(saveBtn)
        }
        content.addView(bottom)
    }

    private fun runAdvanced(pv: ProgressViews, resultBox: LinearLayout) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // V-H2: a double-tapped Compress must not start two encodes.
        if (singleRunActive) return
        singleRunActive = true
        // V-H1: capture the run generation — if the user leaves
        // mid-compress, onDone must do nothing (no result screen,
        // no status write, no done notification).
        val runGen = singleRunGeneration
        // v0.1.260 (audit H2): Optimize one-shot — when set, this run
        // uses CRF mode at the override CRF (38) instead of the user's
        // settings. Consumed here, so the next normal run uses the
        // user's own settings again. A fresh Compress tap resets the
        // tried-flag so Optimize is offered again.
        val optCrf = advOptimizeCrf
        advOptimizeCrf = null
        if (optCrf == null) advOptimizeTried = false
        val effUseBitrate = optCrf == null && advUseBitrate
        // (v0.1.277 V-M4): this block moved ABOVE the progress
        // dialog — the dialog must show the CRF the encode REALLY
        // uses (incl. the Smart-CRF floor below), not the user's
        // picked CRF. It only reads probeInfo / inputSize / the
        // option fields, so computing it early changes nothing
        // about the encode itself.
        // v0.1.235 (user 2026-12-02 14:19 IST): Advanced auto-switch
        // — SAME rule as Multi (v0.1.231), SILENT (user confirmed
        // 14:19 IST: "silent a than"). If the user picked Ultra Slow
        // ("veryslow") but the video is low-bitrate (Smart CRF 38,
        // <500 kbps), Ultra Slow is useless — same size, much longer
        // time. So at ENCODE time, silently switch the preset to
        // "medium" (user 2026-12-02 17:50 IST: "Medium la
        // veikanum" — Fast/veryfast is too different from Ultra
        // Slow). High-bitrate videos keep veryslow. The UI still
        // shows "Ultra Slow" as selected.
        // v0.1.242 (user 2026-12-02 17:46 IST, picked option A):
        // the preset switch alone does NOT fix the size — the user's
        // CRF can still be too low for a low-bitrate video and the
        // output comes out BIGGER (31.2 → 32.5 MB at CRF 28, phone
        // test 17:44 IST). So for low-bitrate videos, ALSO raise
        // the CRF to the Smart CRF — maxOf(user CRF, Smart CRF),
        // same rule as Multi. CRF mode only (not bitrate mode).
        // SILENT, like the preset — the UI still shows the user's
        // CRF / "Ultra Slow".
        // v0.1.243 (user 2026-12-02 17:52 IST: "logic aa patha nee
        // tha fixes sollanum" — be intelligent, don't just wait for
        // input): the CRF problem is NOT Ultra-Slow-only. ANY preset
        // with a too-low CRF on a low-bitrate video makes a bigger
        // file — the CRF decides size, not the preset. So the Smart
        // CRF floor now applies to ALL presets for low-bitrate
        // videos (Smart CRF 38), not just Ultra Slow. High-bitrate
        // videos are untouched — a low CRF there is a real quality
        // choice, the input has detail worth keeping.
        // User 2026-12-02 17:55 IST: "No Already Optimize nu Epayu
        // vara kootathu.. As possible Pani kotukanum.. But -ve values
        // vara kootathu, Compress perfect a handle pananum." — the
        // "Already optimized" message must NEVER appear, the app
        // must compress as much as possible and give the result, and
        // negative values must never show. So NO "Already optimized"
        // safety net on the result screen — the CRF floor above is
        // the fix that makes the file smaller, so the message and
        // the negative values never arise in the first place.
        val advSmartCrf: Int = run {
            // v0.1.260 (audit H5): probe failed — duration unknown, so
            // the bitrate can't be computed. The old code coerced the
            // duration to 1s, making the bitrate look huge and forcing
            // CRF 23 for most files (a guess from a fake bitrate).
            // Return Balanced (28), the safe middle — the user's CRF
            // then wins (see effAdvCrf below).
            val durMs = probeInfo?.durationMs ?: 0L
            if (durMs <= 0) return@run 28
            val durSec = (durMs / 1000.0).coerceAtLeast(1.0)
            val bitrateKbps = (inputSize * 8.0 / 1000.0) / durSec
            when {
                bitrateKbps >= 3000 -> 23
                bitrateKbps >= 1200 -> 28
                bitrateKbps >= 500 -> 33
                else -> 38
            }
        }
        val effAdvPreset: String = run {
            if (advPreset != "veryslow") return@run advPreset
            if (advSmartCrf < 38) return@run "veryslow"
            "medium"
        }
        val effAdvCrf: Int = optCrf ?: run {
            if (advUseBitrate) return@run advCrf
            if (advSmartCrf < 38) return@run advCrf
            maxOf(advCrf, advSmartCrf)
        }
        // v0.1.206: progress shows in a POPUP (user 2026-11-30) —
        // not inline. The dialog appears immediately on Compress tap.
        val modeText = if (effUseBitrate) "${formatMbps(advBitrateMbps)} Mbps" else "CRF $effAdvCrf"
        val progDialog = AppTheme.dialog(this)
        progDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        progDialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        progDialog.setCancelable(false)
        val progOuter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val progCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        progCard.addView(TextView(this).apply {
            text = "Compressing…"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        progCard.addView(TextView(this).apply {
            text = "$modeText  •  ${advCodec.name}  •  ${advRes.label}  •  ${advFormat.uppercase()}"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        val progBar = LinearProgressIndicator(this).apply {
            progress = 0
            setIndicatorColor(AppTheme.pick(pinkDark, 0xFFFF6FA5.toInt()))
            trackColor = AppTheme.progressTrack(0xFFF8BBD0.toInt())
            trackStopIndicatorSize = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        progCard.addView(progBar)
        val progPct = TextView(this).apply {
            text = "0%"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        progCard.addView(progPct)
        // v0.1.236 (user 2026-12-02 14:46 IST): "compress stop with
        // close popup" — the Advanced progress popup had NO close
        // option (setCancelable(false), no button). Add a Cancel
        // button (same style as Convert's, v0.1.199): stops the
        // encode + closes the popup. onDone returns silently on a
        // cancel (not a failure).
        var advCancelled = false
        val advCancelBtn = popupPillButton("Cancel", false) {
            advCancelled = true
            try { progDialog.dismiss() } catch (_: Throwable) { }
            try { VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
            try { VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
        }
        progCard.addView(advCancelBtn)
        progOuter.addView(progCard)
        progDialog.setContentView(progOuter)
        progDialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        progDialog.show()
        activeCompressDialog = progDialog
        val ext = advFormat.lowercase()
        val out = protectResult(File(cacheDir, "femilaa_adv_${System.currentTimeMillis()}.$ext"))
        // v0.1.245: notification during Advanced compress (user
        // 2026-12-02 18:45 IST). Hidden in onDone below, in every
        // path (success / failure / cancel). v0.1.350: the
        // notification Cancel / service timeout share this
        // handler with the popup Cancel's state.
        showSingleCompressNotification("Compressing video…") { timeout ->
            if (!advCancelled) {
                advCancelled = true
                singleRunGeneration++
                try { progDialog.dismiss() } catch (_: Throwable) { }
                hideSingleCompressNotification()
                try { VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
                try { VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
                singleRunActive = false
                if (timeout) {
                    pv.status.text =
                        "Processing stopped — Android time limit reached. Please try again."
                    toast("Processing stopped — Android time limit reached")
                }
            }
        }
        pv.status.text = "Compressing… $modeText, ${advCodec.name}, ${advRes.label}, ${advFormat.uppercase()}"
        pv.result.text = ""
        resultBox.removeAllViews()
        val opts = VideoToolsEngine.AdvancedOptions(
            effAdvCrf, effUseBitrate, advBitrateMbps, advRes, advFps, advCodec,
            advAudioKeep, advAudioBitrate, advTwoPass, advFormat, effAdvPreset,
            advDenoise, advSharpen, advAudioFormat, advAudioChannels
        )
        VideoToolsEngine.advanced(
            input.absolutePath, out.absolutePath, opts, cacheDir,
            { p ->
                runOnUiThread {
                    // V-M2: -1 = probe failed, no duration.
                    updateProgressViews(progBar, progPct, p)
                    if (p >= 0) SingleCompressService.updateProgress(p)
                }
            },
            { ok, msg ->
                runOnUiThread {
                    // v0.1.246 CRASH FIX (user 2026-12-02 18:49 IST,
                    // screenshot 37635_2_t7mk.jpg): IllegalArgument-
                    // Exception "View not attached to window manager"
                    // at Dialog.dismiss() — the Advanced encode
                    // finished AFTER the Activity's window was gone
                    // (user left the app / phone locked during a
                    // long encode) and the unprotected dismiss()
                    // crashed the app. Quick / Convert / Rotate
                    // already wrap their dismiss in try/catch —
                    // Advanced was the only encode path missing it.
                    try { progDialog.dismiss() } catch (_: Throwable) { }
                    if (advCancelled) {
                        try { out.delete() } catch (_: Throwable) { }
                    }
                    // (v0.1.277 V-M1): generation check FIRST,
                    // before hiding the notification or clearing
                    // singleRunActive — a stale onDone must not
                    // touch a NEW run's notification / guard.
                    // Dismissing this run's OWN dialog above stays
                    // (a different Dialog instance from any new
                    // run's). V-H1: the user left mid-compress — a
                    // stale onDone must not show a result, write
                    // status, or post a done notification.
                    if (runGen != singleRunGeneration) return@runOnUiThread
                    // v0.1.245: hide the notification in every path
                    // (success / failure / cancel).
                    hideSingleCompressNotification()
                    singleRunActive = false
                    // v0.1.236: user-cancelled — back to the Advanced
                    // screen, silently (a cancel is not a failure).
                    if (advCancelled) return@runOnUiThread
                    if (ok && out.exists() && out.length() > 0) {
                        notifyEncodeDoneIfBackground("Compress complete", "Tap to view your result")
                        val after = out.length()
                        pv.status.text = "Done — see the preview"
                        // v0.1.260 (audit H2): never show a negative
                        // "% smaller" — when the output is bigger, say
                        // so plainly; the result screen offers Optimize.
                        pv.result.text = if (after < inputSize) {
                            "${FileUtils.formatSize(inputSize)} → ${FileUtils.formatSize(after)} " +
                                "(${FileUtils.savedPercent(inputSize, after)})"
                        } else {
                            "${FileUtils.formatSize(inputSize)} → ${FileUtils.formatSize(after)} (bigger than original)"
                        }
                        val mime = when (ext) {
                            "mkv" -> "video/x-matroska"
                            "mov" -> "video/quicktime"
                            else -> "video/mp4"
                        }
                        // No direct save — result screen first
                        // (v0.1.204 redesign): preview + Save, or
                        // Optimize when the output came out bigger.
                        showAdvancedResult(out, ext, mime, effAdvCrf, effUseBitrate, !advOptimizeTried) {
                            // Optimize: one stronger re-encode at CRF 38.
                            // The button appears immediately in the result
                            // screen — no extra waiting. Deletes the
                            // bigger temp file first so it never leaks.
                            try { out.delete() } catch (_: Throwable) { }
                            advOptimizeCrf = 38
                            advOptimizeTried = true
                            runAdvanced(pv, resultBox)
                        }
                    } else {
                        pv.status.text = "Failed: $msg"
                        toast("Failed: $msg")
                    }
                }
            },
            // V-H1: pass 2 must not start for a discarded run
            // (user left / cancelled during pass 1).
            { runGen != singleRunGeneration || advCancelled }
        )
    }

    // ------------------------------------------------------------------
    // Convert — 12 formats (user 2026-11-24: MTS removed, most-used
    // order, preview + format badge on top, dynamic details box,
    // result screen — no direct save).
    // ------------------------------------------------------------------

    private var convertFormat = VideoToolsEngine.ConvertFormat.MP4
    private var convertRes = VideoCompressor.Resolution.ORIGINAL

    /** Convert top: square preview on the LEFT + video info beside
     * it + a small badge showing the CURRENT (input) format, so it
     * is clear at a glance. Tap the preview for the full-screen
     * player. */
    private fun convertHeaderCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val preview = ExoVideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
        inputUri?.let { preview.setVideoURI(it) }
        preview.onPrepared = {
            try {
                preview.seekTo(1000)
            } catch (_: Throwable) {
            }
        }
        preview.onError = {
            toast("Couldn't play this video")
        }
        preview.setOnClickListener {
            val uri = inputUri ?: return@setOnClickListener
            showFullScreenPlayer(uri)
        }
        activeVideoViews.add(preview)
        card.addView(preview)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        val name = TextView(this).apply {
            text = inputName
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val p = probeInfo
        val details = StringBuilder(FileUtils.formatSize(inputSize))
        if (p != null) {
            if (p.durationMs > 0) details.append("  •  ").append(formatDuration(p.durationMs))
            if (p.width > 0 && p.height > 0) details.append("  •  ${p.width}×${p.height}")
            if (!p.hasAudio) details.append("  •  no audio")
        }
        val meta = TextView(this).apply {
            text = details.toString()
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        // Current (input) format badge — LIGHT + professional
        // (user 2026-11-24: no solid pink box). White pill with a
        // thin pink outline + pink text.
        val ext = inputName.substringAfterLast('.', "").uppercase().ifEmpty { "VIDEO" }
        val badge = TextView(this).apply {
            text = ext
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(pinkBorder))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        info.addView(name)
        info.addView(meta)
        info.addView(badge)
        card.addView(info)
        return card
    }

    /** Convert Resolution — 8-button GridLayout (v0.1.213, user
     *  2026-12-01 07:29 IST, screenshot 37389_24_8yd0.jpg): "Convert
     *  layu, Resolution oda UI nala ila... Total aa resolution la 9
     *  button irku, But 320p remove panitalam... So ipo 8 button..
     *  So 8 button aa mela convert to la iruka mari Perfect align
     *  and size la fit panitu... 2 row la super aa panitanum.. Same
     *  as covert to mari." 320p (P320) is REMOVED from Convert's
     *  Resolution ONLY — the shared resolutionOpts() and the Quick
     *  More popup (which the user confirmed includes 320p) and the
     *  Advanced Resolution popup keep all 9. The 8 remaining
     *  (Original, 1080p, 960p, 720p, 640p, 480p, 360p, 240p) are
     *  laid out in a GridLayout with columnCount = 4 and equal
     *  weight (1f) per chip — the SAME layout as the CONVERT TO
     *  grid above — so they form 2 perfect rows of 4, same size
     *  and alignment as CONVERT TO. Convert ONLY. */
    private fun convertResolutionGrid(selected: VideoCompressor.Resolution, onSelect: (VideoCompressor.Resolution) -> Unit): GridLayout {
        val opts = resolutionOpts().filter { it.second != VideoCompressor.Resolution.P320 }
        val grid = GridLayout(this).apply {
            columnCount = 4
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val chips = mutableListOf<TextView>()
        for ((label, res) in opts) {
            val c = chip(label, res == selected) {
                onSelect(res)
                for ((j, cc) in chips.withIndex()) setChipSelected(cc, opts[j].second == res)
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            c.layoutParams = lp
            chips.add(c)
            grid.addView(c)
        }
        return grid
    }

    private fun showConvertScreen() {
        val content = newToolOverlay("Convert Video")
        content.addView(convertHeaderCard())
        content.addView(sectionLabel("CONVERT TO"))
        val convertBtn = actionButton("Convert to ${convertFormat.label}") {
            runConvert()
        }
        // Details box — shows the selected format's spec + where it
        // plays. Updates live when a format chip is tapped.
        val detailsTitle = TextView(this).apply {
            text = convertFormat.label
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val detailsText = TextView(this).apply {
            text = convertFormat.details
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val detailsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        detailsBox.addView(detailsTitle)
        detailsBox.addView(detailsText)
        // (audit L-V1): the resolution picker does nothing for GIF —
        // buildConvert12Command hardcodes fps=12, scale=480 for GIF
        // and ignores the picked resolution. Built here (before the
        // format chips) so the chip tap handler can hide / show it.
        val resLabel = sectionLabel("RESOLUTION")
        val resGrid = convertResolutionGrid(convertRes) { convertRes = it }
        fun syncResVisibility() {
            val hide = convertFormat.isGif
            resLabel.visibility = if (hide) View.GONE else View.VISIBLE
            resGrid.visibility = if (hide) View.GONE else View.VISIBLE
        }
        syncResVisibility()
        val grid = GridLayout(this).apply {
            columnCount = 4
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val fmtChips = mutableListOf<TextView>()
        val formats = VideoToolsEngine.ConvertFormat.values()
        for (fmt in formats) {
            val c = chip(fmt.label, fmt == convertFormat) {
                convertFormat = fmt
                for ((j, cc) in fmtChips.withIndex()) setChipSelected(cc, formats[j] == convertFormat)
                convertBtn.text = "Convert to ${convertFormat.label}"
                detailsTitle.text = fmt.label
                detailsText.text = fmt.details
                // (audit L-V1): GIF ignores the resolution picker —
                // hide it; the details text already says "480px".
                syncResVisibility()
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            c.layoutParams = lp
            fmtChips.add(c)
            grid.addView(c)
        }
        content.addView(grid)
        content.addView(detailsBox)
        content.addView(resLabel)
        // v0.1.213 (user 2026-12-01 07:29 IST): Convert uses the
        // 8-button equal-width grid (320p removed, 2 rows of 4,
        // same as CONVERT TO) — NOT the shared resolutionChips
        // (uneven rows, 9 buttons).
        content.addView(resGrid)
        // (v0.1.277 L-4): status line for run failures (Convert
        // used to be toast-only, unlike Quick / Advanced / Audio /
        // Cut / Crop / Capture / Attach). Hidden until a run
        // fails; a new run clears it (see runConvert).
        val convertStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        content.addView(convertStatus)
        convertStatusView = convertStatus
        // Convert button PINNED to the bottom (user 2026-11-25):
        // added to the overlay root, below the ScrollView, NOT to
        // the scroll content. The middle space stays empty for now.
        (toolOverlay as? LinearLayout)?.addView(convertBtn)
    }

    private fun runConvert() {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // V-H2: a double-tapped Convert must not start two encodes.
        if (singleRunActive) return
        singleRunActive = true
        // (v0.1.277 L-4): clear any previous failure status.
        convertStatusView?.let { it.visibility = View.GONE; it.text = "" }
        // V-H1: capture the run generation — if the user leaves
        // mid-convert, onDone must do nothing.
        val runGen = singleRunGeneration
        val fmt = convertFormat
        val out = protectResult(File(cacheDir, "femilaa_convert_${System.currentTimeMillis()}.${fmt.extension}"))
        // v0.1.199: Convert ONLY gets a Cancel button (user
        // 2026-11-27). Tapping it stops the FFmpeg session and the
        // dialog; onDone then returns silently (not a failure).
        var cancelled = false
        val loading = showCompressLoadingDialog(
            "To ${fmt.label}  •  ${convertRes.label}", "Converting…",
            showCancel = true,
            onCancel = {
                cancelled = true
                VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE)
                VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE)
            }
        )
        // v0.1.245: notification during Convert (user 2026-12-02
        // 18:47 IST: notification in ALL tools).
        showSingleCompressNotification("Converting video…")
        VideoToolsEngine.convert12(
            input.absolutePath, out.absolutePath, fmt, convertRes,
            { p ->
                runOnUiThread {
                    // V-M2: -1 = probe failed, no duration.
                    updateProgressViews(loading.progress, loading.percent, p)
                    if (p >= 0) SingleCompressService.updateProgress(p)
                }
            },
            { ok, msg ->
                runOnUiThread {
                    try {
                        loading.dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                    // (v0.1.277 V-M1): generation check FIRST,
                    // before hiding the notification or clearing
                    // singleRunActive — a stale onDone must not
                    // touch a NEW run's notification / guard.
                    // Dismissing this run's OWN dialog above stays
                    // (a different Dialog instance from any new
                    // run's). V-H1: the user left mid-convert — a
                    // stale onDone must not show a result or post a
                    // done notification.
                    if (runGen != singleRunGeneration) return@runOnUiThread
                    hideSingleCompressNotification()
                    singleRunActive = false
                    // User-cancelled: back to the Convert screen,
                    // silently — a cancel is not a failure.
                    if (cancelled) return@runOnUiThread
                    if (ok && out.exists() && out.length() > 0) {
                        // No direct save — NEW result screen first
                        // (user 2026-11-25: process + result in a
                        // new screen like before).
                        notifyEncodeDoneIfBackground("Convert complete", "Tap to view your result")
                        showConvertResult(out, fmt)
                    } else {
                        // (v0.1.277 L-4): failure was toast-only —
                        // write the status line too, like the other
                        // tools (same text as the toast's reason).
                        convertStatusView?.let { it.text = "Failed: $msg"; it.visibility = View.VISIBLE }
                        toast("Convert failed: $msg")
                    }
                }
            }
        )
    }

    /** Convert result — NEW screen, NO direct save (user 2026-11-24).
     * Small top preview + saved size + Play preview. Save saves
     * (then the professional Saved popup); Back returns to the
     * Convert options with the same video and settings. */
    private fun showConvertResult(out: File, fmt: VideoToolsEngine.ConvertFormat) {
        val after = out.length()
        // (audit M-V1, H2 pattern): Convert to AVI / WMV / MPG uses
        // fixed -q:v 3 on old codecs and ROUTINELY produces a bigger
        // file. Never show a negative "% smaller" in green, and
        // never offer Save for a bigger file — Back only. No
        // Optimize button here: this is a format change, not a
        // compression with a stronger CRF to try.
        // v0.1.364 (Low): GIF is a FORMAT change, not a
        // compression — a GIF bigger than the source video is
        // still the file the user asked for, so it stays
        // saveable (labelled honestly below). Other formats
        // keep the never-save-bigger rule.
        val biggerThanOriginal = after >= inputSize
        val isBigger = biggerThanOriginal && !fmt.isGif
        // Fixed screen: flexible preview absorbs leftover height,
        // Back/Save row pinned to the bottom — no empty bottom.
        val content = newFixedToolOverlay("Result")
        val preview = ExoVideoView(this).apply {
            // Flexible preview (weight 1, min 180dp): tall screens
            // grow the preview instead of leaving dead space
            // below the Back/Save row. FIT aspect, never stretched.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
            minimumHeight = dp(180)
        }
        preview.setVideoURI(Uri.fromFile(out))
        content.addView(preview)
        activeVideoViews.add(preview)
        val playBtn = popupPillButton("▶  Play preview", false) {
            showFullScreenPlayer(Uri.fromFile(out))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(12) }
        }
        content.addView(playBtn)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val sizes = TextView(this).apply {
            text = "${FileUtils.formatSize(inputSize)}  →  ${FileUtils.formatSize(after)}"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
        }
        val saved = TextView(this).apply {
            if (isBigger) {
                text = "Bigger than original"
                setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
            } else if (biggerThanOriginal) {
                text = "Bigger than original — GIF format"
                setTextColor(getColor(R.color.femilaa_text_secondary))
            } else {
                text = FileUtils.savedPercent(inputSize, after)
                setTextColor(getColor(R.color.femilaa_success))
            }
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val detail = TextView(this).apply {
            // GIF ignores the picked resolution (the engine
            // hardcodes fps=12,scale=480) — label the real 480p.
            text = "${fmt.label}  •  ${if (fmt.isGif) "480p" else convertRes.label}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(sizes)
        card.addView(saved)
        card.addView(detail)
        content.addView(card)
        // Pinned bottom row: Back (outline) / Save (filled pink),
        // equal weight, 52dp — same professional style everywhere.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        if (isBigger) {
            // (audit M-V1): a bigger file is never offered as a Save.
            val backBtn = popupPillButton("Back", false) {
                showConvertScreen()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
                )
            }
            bottom.addView(backBtn)
        } else {
            val backBtn = popupPillButton("Back", false) {
                showConvertScreen()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginEnd = dp(6) }
            }
            val saveBtn = popupPillButton("Save", true) {
                if (fmt.isGif) {
                    saveVideoAndShow(out, "Pictures/Femilaa", "GIF", fmt.mime, MediaStoreSaver.Kind.IMAGE)
                } else {
                    saveVideoAndShow(out, "Movies/Femilaa", fmt.label, fmt.mime)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                    .apply { marginStart = dp(6) }
            }
            bottom.addView(backBtn)
            bottom.addView(saveBtn)
        }
        content.addView(bottom)
    }

    // ------------------------------------------------------------------
    // Rotate.
    // ------------------------------------------------------------------

    /** Rotate Video v2 (v0.1.199, mockup rotate-redesign-mockup-v2):
     * compact file card → LIVE preview 220dp (video WITH the
     * selected rotation applied live) → FREE rotation slider
     * 0-360° → preset chips (90 / -90 / 180 / Flip H / Flip V /
     * Reset) → Zoom slider 100-200% + pinch-to-zoom and drag-to-
     * move on the preview → "Rotate" pinned bottom. Fixed screen,
     * no scroll. */
    /** Canvas-drawn icon for the Rotate buttons (v0.1.200 rework):
     * Left 90 / Right 90 circular arrows, Flip H / Flip V double
     * arrows. Drawn, not a font glyph, so it renders identically
     * on every phone. kind: 0 = Left 90, 1 = Right 90, 2 = Flip H,
     * 3 = Flip V. */
    private inner class RotateGlyphView(context: Context, val kind: Int) : View(context) {
        private var selected = false

        fun setSelectedState(sel: Boolean) {
            if (sel != selected) {
                selected = sel
                invalidate()
            }
        }

        private fun arrowhead(
            canvas: Canvas, tipX: Float, tipY: Float,
            dirX: Float, dirY: Float, len: Float, halfW: Float, paint: Paint
        ) {
            val baseX = tipX - dirX * len
            val baseY = tipY - dirY * len
            val px = -dirY
            val py = dirX
            val path = Path().apply {
                moveTo(tipX, tipY)
                lineTo(baseX + px * halfW, baseY + py * halfW)
                lineTo(baseX - px * halfW, baseY - py * halfW)
                close()
            }
            canvas.drawPath(path, paint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val col = if (selected) pinkDark else getColor(R.color.femilaa_text)
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = AppTheme.tint(col)
                style = Paint.Style.STROKE
                strokeWidth = 5f * d
                strokeCap = Paint.Cap.ROUND
            }
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = AppTheme.tint(col)
                style = Paint.Style.FILL
            }
            val cx = width / 2f
            val cy = height / 2f
            val r = Math.min(width, height) * 0.32f
            when (kind) {
                0, 1 -> {
                    // Circular arrow, head at the top: Right 90 turns
                    // clockwise (head points right), Left 90 turns
                    // counter-clockwise (head points left).
                    val start = if (kind == 1) 0f else 180f
                    val sweep = if (kind == 1) 270f else -270f
                    val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                    canvas.drawArc(oval, start, sweep, false, stroke)
                    val endDeg = start + sweep // 270 (top) for both
                    val er = Math.toRadians(endDeg.toDouble())
                    val ex = cx + r * Math.cos(er).toFloat()
                    val ey = cy + r * Math.sin(er).toFloat()
                    val tanDeg = if (kind == 1) endDeg + 90f else endDeg - 90f
                    val tr = Math.toRadians(tanDeg.toDouble())
                    val tx = Math.cos(tr).toFloat()
                    val ty = Math.sin(tr).toFloat()
                    val tipL = r * 0.45f
                    val tipX = ex + tx * tipL
                    val tipY = ey + ty * tipL
                    val baseX = ex - tx * tipL * 0.2f
                    val baseY = ey - ty * tipL * 0.2f
                    val hw = r * 0.32f
                    val px = -ty
                    val py = tx
                    val path = Path().apply {
                        moveTo(tipX, tipY)
                        lineTo(baseX + px * hw, baseY + py * hw)
                        lineTo(baseX - px * hw, baseY - py * hw)
                        close()
                    }
                    canvas.drawPath(path, fill)
                }
                2 -> {
                    // Flip H: horizontal double arrow + vertical mirror line.
                    val y = cy
                    val x0 = cx - r
                    val x1 = cx + r
                    canvas.drawLine(x0, y, x1, y, stroke)
                    arrowhead(canvas, x0, y, -1f, 0f, r * 0.45f, r * 0.32f, fill)
                    arrowhead(canvas, x1, y, 1f, 0f, r * 0.45f, r * 0.32f, fill)
                    val div = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = AppTheme.border(0xFFBDBDBD.toInt())
                        style = Paint.Style.STROKE
                        strokeWidth = 3f * d
                    }
                    canvas.drawLine(cx, cy - r * 0.95f, cx, cy + r * 0.95f, div)
                }
                else -> {
                    // Flip V: vertical double arrow + horizontal mirror line.
                    val x = cx
                    val y0 = cy - r
                    val y1 = cy + r
                    canvas.drawLine(x, y0, x, y1, stroke)
                    arrowhead(canvas, x, y0, 0f, -1f, r * 0.45f, r * 0.32f, fill)
                    arrowhead(canvas, x, y1, 0f, 1f, r * 0.45f, r * 0.32f, fill)
                    val div = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = AppTheme.border(0xFFBDBDBD.toInt())
                        style = Paint.Style.STROKE
                        strokeWidth = 3f * d
                    }
                    canvas.drawLine(cx - r * 0.95f, cy, cx + r * 0.95f, cy, div)
                }
            }
        }
    }

    // Professional Play/Pause button for the Video Cutter (user
    // 2026-11-28): a 56dp LITE circle — LIGHT PINK fill, thin pink
    // border, pink icon — with a crisp Canvas-drawn glyph: play
    // triangle when paused, two rounded pause bars when playing.
    // No text glyphs, so it renders the same on every phone.
    // (User 2026-11-28 19:03 IST: "Play button professional
    // lite" — the solid pink circle was too heavy.)
    // v0.1.213 (user 2026-12-01 07:31 IST): the fill was pure
    // WHITE, so the circle vanished against the white background
    // and only a thin pink ring showed — "worst". Now a very
    // light pink fill (pinkCard) so the circle reads clearly
    // while staying lite (NOT the heavy solid pink).
    private inner class PlayPauseButton(context: Context) : View(context) {
        var playing = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f
            val r = Math.min(width, height) / 2f
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = AppTheme.bg(pinkCard)
                style = Paint.Style.FILL
            }
            canvas.drawCircle(cx, cy, r, bg)
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = AppTheme.border(pinkDark)
                style = Paint.Style.STROKE
                strokeWidth = 2f * d
            }
            canvas.drawCircle(cx, cy, r - d, border)
            val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = AppTheme.tint(pinkDark)
                style = Paint.Style.FILL
            }
            if (!playing) {
                // Play triangle, pointing right.
                val s = r * 0.52f
                val path = Path().apply {
                    moveTo(cx - s * 0.55f, cy - s)
                    lineTo(cx - s * 0.55f, cy + s)
                    lineTo(cx + s * 0.85f, cy)
                    close()
                }
                canvas.drawPath(path, icon)
            } else {
                // Pause: two rounded vertical bars.
                val barW = r * 0.28f
                val barH = r * 0.95f
                val gap = r * 0.22f
                val round = barW * 0.5f
                canvas.drawRoundRect(
                    cx - gap - barW, cy - barH / 2f,
                    cx - gap, cy + barH / 2f, round, round, icon
                )
                canvas.drawRoundRect(
                    cx + gap, cy - barH / 2f,
                    cx + gap + barW, cy + barH / 2f, round, round, icon
                )
            }
        }
    }

    private fun showRotateScreen() {
        val content = newFixedToolOverlay("Rotate Video")
        val card = fileInfoCard()
        (card.getChildAt(0) as? TextView)?.let {
            it.maxLines = 1
            it.ellipsize = android.text.TextUtils.TruncateAt.END
        }
        content.addView(card)
        // LIVE preview — LARGE black box. The video view inside is
        // sized to the ROTATED bounding box (see layoutRotatePreview)
        // so the true rotated output shows, never cropped (v0.1.200
        // rework — the v0.1.199 fixed 220dp box cropped 90-degree
        // turns top and bottom).
        val previewBox = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.BLACK)
                cornerRadius = dp(12).toFloat()
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(tallPreviewHeightDp())
            ).apply { topMargin = dp(12) }
        }
        val preview = ExoVideoView(this, useTextureView = true).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        inputUri?.let { preview.setVideoURI(it) }
        previewBox.addView(preview)
        rotatePreviewView = preview
        activeVideoViews.add(preview)
        val badge = TextView(this).apply {
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(Color.WHITE))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.bg(pinkDark))
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
            }
        }
        previewBox.addView(badge)
        content.addView(previewBox)
        // Readout under the preview: "90 deg - Rotated right".
        val readout = TextView(this).apply {
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        content.addView(readout)
        // (v0.1.277 L-4): status line for run failures (Rotate
        // used to be toast-only, unlike Quick / Advanced / Audio /
        // Cut / Crop / Capture / Attach). Hidden until a run
        // fails; a new run clears it (see runRotate).
        val rotateStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        content.addView(rotateStatus)
        rotateStatusView = rotateStatus
        // Total angle, normalised to -180..180 for display/encode.
        fun totalAngle(): Float {
            var a = (rotateBase90 + rotateFine) % 360f
            if (a > 180f) a -= 360f
            if (a < -180f) a += 360f
            return a
        }
        fun readoutText(): String {
            val deg = Math.round(totalAngle())
            val parts = mutableListOf<String>()
            parts.add("$deg deg")
            if (deg > 0) parts.add("Rotated right")
            if (deg < 0) parts.add("Rotated left")
            if (rotateFlipH) parts.add("Flip H")
            if (rotateFlipV) parts.add("Flip V")
            return parts.joinToString(" - ")
        }
        // Size the inner video view to the rotated bounding box and
        // apply the transform (rotation + flips). The preview BOX
        // height ADAPTS to the rotated video's aspect (v0.1.201):
        // a 90-degree turn makes a portrait video landscape, so the
        // box becomes a landscape rectangle and the video fills it
        // edge to edge — no big black bars, the preview looks exactly
        // like the output. Clamped so the box never gets too short
        // or too tall. (User 2026-11-28: "preview it's not good..
        // Need Perfect exact preview.")
        fun layoutRotatePreview() {
            val p = probeInfo ?: return
            val w = p.width.toFloat()
            val h = p.height.toFloat()
            if (w <= 0f || h <= 0f) return
            val ow = previewBox.width.toFloat()
            if (ow <= 0f) return
            val total = rotateBase90 + rotateFine
            val rad = Math.toRadians(total.toDouble())
            val cos = Math.abs(Math.cos(rad))
            val sin = Math.abs(Math.sin(rad))
            val bw = w * cos + h * sin
            val bh = w * sin + h * cos
            val idealBoxH = (ow * bh / bw).toInt()
            val newBoxH = idealBoxH.coerceIn(dp(200), dp(tallPreviewHeightDp()))
            val boxLp = previewBox.layoutParams as LinearLayout.LayoutParams
            if (boxLp.height != newBoxH) {
                boxLp.height = newBoxH
                previewBox.layoutParams = boxLp
            }
            val oh = newBoxH.toFloat()
            val k = minOf(ow / bw, oh / bh)
            val vw = (k * w).toInt().coerceAtLeast(2)
            val vh = (k * h).toInt().coerceAtLeast(2)
            preview.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
            preview.rotation = total
            preview.scaleX = if (rotateFlipH) -1f else 1f
            preview.scaleY = if (rotateFlipV) -1f else 1f
            preview.requestLayout()
            // Badge straddles the top edge of the rotated frame.
            val bboxH = (k * bh).toInt()
            val innerTop = ((oh - bboxH) / 2).toInt()
            val badgeLp = badge.layoutParams as FrameLayout.LayoutParams
            badgeLp.topMargin = (innerTop - dp(14)).coerceAtLeast(0)
            badge.requestLayout()
        }
        // The four buttons (declared before refresh so it can paint them).
        val rotateBtns = mutableListOf<Triple<LinearLayout, RotateGlyphView, TextView>>()
        fun paintRotateButtons() {
            for ((btn, glyph, lab) in rotateBtns) {
                val sel = when (glyph.kind) {
                    0 -> rotateBase90 == 270
                    1 -> rotateBase90 == 90
                    2 -> rotateFlipH
                    else -> rotateFlipV
                }
                btn.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(16).toFloat()
                    if (sel) {
                        setColor(AppTheme.bg(pinkCard))
                        setStroke(dp(2), AppTheme.border(pinkBorder))
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                }
                glyph.setSelectedState(sel)
                lab.setTextColor(if (sel) AppTheme.text(pinkDark) else getColor(R.color.femilaa_text))
            }
        }
        fun refreshRotateUI() {
            badge.text = "${Math.round(totalAngle())} deg"
            readout.text = readoutText()
            paintRotateButtons()
            layoutRotatePreview()
        }
        fun rotateButton(kind: Int, label: String): LinearLayout {
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(6), dp(10), dp(6), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (kind < 3) marginEnd = dp(8)
                }
            }
            val glyph = RotateGlyphView(this, kind).apply {
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            }
            val lab = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            btn.addView(glyph)
            btn.addView(lab)
            rotateBtns.add(Triple(btn, glyph, lab))
            return btn
        }
        val btnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val btnLeft = rotateButton(0, "Left 90").apply {
            setOnClickListener {
                rotateBase90 = ((rotateBase90 - 90) % 360 + 360) % 360
                refreshRotateUI()
            }
        }
        val btnRight = rotateButton(1, "Right 90").apply {
            setOnClickListener {
                rotateBase90 = (rotateBase90 + 90) % 360
                refreshRotateUI()
            }
        }
        val btnFlipH = rotateButton(2, "Flip H").apply {
            setOnClickListener {
                rotateFlipH = !rotateFlipH
                refreshRotateUI()
            }
        }
        val btnFlipV = rotateButton(3, "Flip V").apply {
            setOnClickListener {
                rotateFlipV = !rotateFlipV
                refreshRotateUI()
            }
        }
        btnsRow.addView(btnLeft)
        btnsRow.addView(btnRight)
        btnsRow.addView(btnFlipH)
        btnsRow.addView(btnFlipV)
        content.addView(btnsRow)
        // Fine-tune slider (-45..+45, default 0) + end labels.
        // Initial position follows the persisted fine-tune value
        // (Back from the result screen keeps the settings).
        val fineRow = sliderRow("FINE TUNE", 90, (rotateFine + 45).toInt(), { p -> "${p - 45}°" }) { p ->
            rotateFine = (p - 45).toFloat()
            refreshRotateUI()
        }
        content.addView(fineRow)
        val fineEnds = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        fineEnds.addView(TextView(this).apply {
            text = "-45 deg"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        fineEnds.addView(TextView(this).apply {
            text = "+45 deg"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        })
        content.addView(fineEnds)
        val hint = TextView(this).apply {
            text = "Tap a button to rotate  |  Slide to fine-tune"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        content.addView(hint)
        // Tap the preview to play / pause.
        previewBox.setOnClickListener {
            try {
                if (preview.isPlaying()) preview.pause() else preview.start()
            } catch (_: Throwable) {
            }
        }
        refreshRotateUI()
        previewBox.post { layoutRotatePreview() }
        // Spacer pins "Rotate" to the bottom.
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        content.addView(spacer)
        val btn = actionButton("Rotate") { runRotate() }
        content.addView(btn)
        // Fit pass: after layout, give the preview box ALL remaining
        // vertical space so the fixed screen fits exactly on any phone.
        content.post {
            val avail = content.height
            if (avail <= 0) return@post
            var used = 0
            for (i in 0 until content.childCount) {
                val ch = content.getChildAt(i)
                if (ch === previewBox || ch === spacer) continue
                val lp = ch.layoutParams as? LinearLayout.LayoutParams
                used += ch.height + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
            }
            val boxLp = previewBox.layoutParams as LinearLayout.LayoutParams
            val targetH = (avail - used - boxLp.topMargin - boxLp.bottomMargin)
                .coerceIn(dp(200), dp(520))
            if (targetH != previewBox.height) {
                previewBox.layoutParams = (previewBox.layoutParams as LinearLayout.LayoutParams).apply {
                    height = targetH
                }
                previewBox.requestLayout()
                previewBox.post { layoutRotatePreview() }
            } else {
                layoutRotatePreview()
            }
        }
    }

    /** Label for the current Rotate settings, e.g. "90° • Flip H"
     * — shown on the result screen and in the loading dialog. */
    private fun rotateTransformLabel(): String {
        val parts = mutableListOf<String>()
        val total = rotateBase90 + rotateFine
        var a = total % 360f
        if (a > 180f) a -= 360f
        if (a < -180f) a += 360f
        val deg = Math.round(a)
        if (deg != 0) parts.add("$deg°")
        if (rotateFlipH) parts.add("Flip H")
        if (rotateFlipV) parts.add("Flip V")
        return if (parts.isEmpty()) "No change" else parts.joinToString(" • ")
    }

    private fun runRotate() {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // Total angle: base 90-steps + fine-tune (-45..45).
        val total = rotateBase90 + rotateFine
        val angle = Math.round(total)
        // Nothing to do?
        if (angle % 360 == 0 && rotateFine == 0f && !rotateFlipH && !rotateFlipV) {
            toast("Choose a rotation first")
            return
        }
        val probe = probeInfo
        if (probe == null || probe.width <= 0 || probe.height <= 0) {
            toast("Could not read this video's size")
            return
        }
        // V-H2: a double-tapped Rotate must not start two encodes.
        if (singleRunActive) return
        // v0.1.364 (M12): storage precheck before any encode.
        if (!CacheManager.hasSpaceFor(this, input.length())) {
            rotateStatusView?.let {
                it.text = "Not enough storage — free some space and try again"
                it.visibility = View.VISIBLE
            }
            toast("Not enough storage — free some space and try again")
            return
        }
        singleRunActive = true
        // (v0.1.277 L-4): clear any previous failure status.
        rotateStatusView?.let { it.visibility = View.GONE; it.text = "" }
        // V-H1: capture the run generation — if the user leaves
        // mid-rotate, onDone must do nothing.
        val runGen = singleRunGeneration
        val out = protectResult(File(cacheDir, "femilaa_rotate_${System.currentTimeMillis()}.mp4"))
        val label = rotateTransformLabel()
        // v0.1.248 (user 2026-12-02 19:13 IST): Cancel button in
        // the Rotate popup — same pattern as Convert (v0.1.199) and
        // Advanced (v0.1.236). Stops the encode + closes the popup;
        // onDone returns silently (a cancel is not a failure).
        var cancelled = false
        val loading = showCompressLoadingDialog(
            label, "Rotating…",
            showCancel = true,
            onCancel = {
                cancelled = true
                VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE)
                VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE)
            }
        )
        // v0.1.245: notification during Rotate (user 2026-12-02
        // 18:47 IST: notification in ALL tools).
        showSingleCompressNotification("Rotating video…")
        // V-M2: probe failed (no duration) — VideoCompressor never
        // sends the -1 signal, so the indeterminate state is set
        // up front here.
        val probeUnknown = probe.durationMs <= 0L
        if (probeUnknown) {
            loading.progress.isIndeterminate = true
            loading.percent.text = "Working…"
        }
        val onDone: (Boolean, String) -> Unit = { ok, msg ->
            runOnUiThread {
                try {
                    loading.dialog.dismiss()
                } catch (_: Throwable) {
                }
                // (v0.1.277 V-M1): generation check FIRST, before
                // hiding the notification or clearing
                // singleRunActive — a stale onDone must not touch a
                // NEW run's notification / guard. Dismissing this
                // run's OWN dialog above stays (a different Dialog
                // instance from any new run's). V-H1: the user left
                // mid-rotate — a stale onDone must not show a
                // result or post a done notification.
                if (runGen != singleRunGeneration) return@runOnUiThread
                hideSingleCompressNotification()
                singleRunActive = false
                // v0.1.248: user-cancelled — back to the Rotate
                // screen, silently (a cancel is not a failure).
                if (cancelled) return@runOnUiThread
                if (ok && out.exists() && out.length() > 0) {
                    // v0.1.199: NO direct save — result screen first.
                    notifyEncodeDoneIfBackground("Rotate complete", "Tap to view your result")
                    showRotateResult(out)
                } else {
                    // (v0.1.277 L-4): failure was toast-only —
                    // write the status line too, like the other
                    // tools (same text as the toast's reason).
                    rotateStatusView?.let { it.text = "Failed: $msg"; it.visibility = View.VISIBLE }
                    toast("Rotate failed: $msg")
                }
            }
        }
        // Exact fixed modes use the PROVEN transpose/flip path;
        // anything else (fine-tune angle, or angle + flip) uses the
        // free-angle engine at default zoom 1.0 with no pan.
        val a360 = ((angle % 360) + 360) % 360
        val fixedMode: VideoCompressor.RotateMode? = when {
            rotateFine != 0f -> null
            a360 == 90 && !rotateFlipH && !rotateFlipV -> VideoCompressor.RotateMode.CW90
            a360 == 270 && !rotateFlipH && !rotateFlipV -> VideoCompressor.RotateMode.CCW90
            a360 == 180 && !rotateFlipH && !rotateFlipV -> VideoCompressor.RotateMode.ROT180
            a360 == 0 && rotateFlipH && !rotateFlipV -> VideoCompressor.RotateMode.FLIP_H
            a360 == 0 && !rotateFlipH && rotateFlipV -> VideoCompressor.RotateMode.FLIP_V
            a360 == 0 && rotateFlipH && rotateFlipV -> VideoCompressor.RotateMode.ROT180
            else -> null
        }
        if (fixedMode != null) {
            VideoCompressor.rotate(
                input.absolutePath, out.absolutePath, fixedMode,
                { p ->
                    runOnUiThread {
                        if (!probeUnknown) {
                            updateProgressViews(loading.progress, loading.percent, p)
                            SingleCompressService.updateProgress(p)
                        }
                    }
                },
                onDone
            )
        } else {
            VideoCompressor.rotateFree(
                input.absolutePath, out.absolutePath,
                angleDeg = total,
                flipH = rotateFlipH,
                flipV = rotateFlipV,
                zoom = 1f,
                panXFrac = 0f,
                panYFrac = 0f,
                inputW = probe.width,
                inputH = probe.height,
                onProgress = { p ->
                    runOnUiThread {
                        if (!probeUnknown) {
                            updateProgressViews(loading.progress, loading.percent, p)
                            SingleCompressService.updateProgress(p)
                        }
                    }
                },
                onDone = onDone
            )
        }
    }

    /** Rotate result (v0.1.199): rotated video preview + size +
     * Save (ONLY Save publishes) + Back (settings persist — they
     * are fields). Same professional pattern as the Convert /
     * Audio result screens. */
    private fun showRotateResult(out: File) {
        val input = inputFile ?: return
        val content = newFixedToolOverlay("Result")
        val preview = ExoVideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220)
            ).apply { topMargin = dp(12) }
        }
        preview.setVideoURI(Uri.fromFile(out))
        content.addView(preview)
        activeVideoViews.add(preview)
        val playPreview = popupPillButton("▶  Play preview", false) {
            showFullScreenPlayer(Uri.fromFile(out))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(8) }
        }
        content.addView(playPreview)
        val after = out.length()
        val inputSize = input.length()
        // (audit M-V1, H2 pattern): Rotate re-encodes at CRF 28 and
        // often GROWS an already-compressed video. Never show a
        // negative "% smaller" in green, and never offer Save for a
        // bigger file — Back only.
        val isBigger = after >= inputSize
        val sizeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val sizeText = TextView(this).apply {
            text = "${FileUtils.formatSize(inputSize)}  →  ${FileUtils.formatSize(after)}"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        val detail = TextView(this).apply {
            if (isBigger) {
                text = "${rotateTransformLabel()}  •  bigger than original"
                setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
            } else {
                val saved = FileUtils.savedPercent(inputSize, after)
                text = "${rotateTransformLabel()}  •  $saved saved"
                setTextColor(getColor(R.color.femilaa_success))
            }
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        sizeCard.addView(sizeText)
        sizeCard.addView(detail)
        content.addView(sizeCard)
        // Spacer pins Back + Save to the bottom.
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        })
        val backBtn = popupPillButton("Back", false) {
            showRotateScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            )
        }
        content.addView(backBtn)
        // (audit M-V1): no Save for a bigger file — Back only.
        if (!isBigger) {
            val saveBtn = actionButton("Save") {
                saveVideoAndShow(out, "Movies/Femilaa", "MP4", "video/mp4")
            }
            content.addView(saveBtn)
        }
    }

    // ------------------------------------------------------------------
    // Video to Audio — 5 formats.
    // ------------------------------------------------------------------

    private var audioFormat = VideoToolsEngine.AudioFormat.MP3

    private fun showAudioScreen() {
        val content = newToolOverlay("Video to Audio")
        content.addView(fileInfoCard())
        content.addView(sectionLabel("AUDIO FORMAT"))
        val fmts = VideoToolsEngine.AudioFormat.values()
        content.addView(chipRow(fmts.map { it.label }, fmts.indexOf(audioFormat)) { i ->
            audioFormat = fmts[i]
        })
        val note = TextView(this).apply {
            text = "MP3 plays everywhere. FLAC and WAV are lossless (bigger files)."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        content.addView(note)
        val pv = addProgressViews(content)
        val btn = actionButton("Extract Audio") { runAudio(pv) }
        content.addView(btn)
    }

    private fun runAudio(pv: ProgressViews) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // V-H2: a double-tapped Extract must not start two encodes.
        if (singleRunActive) return
        singleRunActive = true
        pv.progress.visibility = View.VISIBLE
        pv.progress.progress = 0
        pv.status.text = "Extracting ${audioFormat.label} audio…"
        pv.result.text = ""
        // v0.1.245: notification during audio extract (user
        // 2026-12-02 18:47 IST: notification in ALL tools).
        showSingleCompressNotification("Extracting audio…")
        val fmt = audioFormat
        val out = protectResult(File(cacheDir, "femilaa_audio_${System.currentTimeMillis()}.${fmt.extension}"))
        // v0.1.270 (C1): capture the run generation — if the user
        // leaves mid-extract, onDone must do nothing (no result
        // screen popping back over the menu).
        val runGen = singleRunGeneration
        VideoToolsEngine.extractAudio(
            input.absolutePath, out.absolutePath, fmt,
            { p ->
                runOnUiThread {
                    // V-M2: -1 = probe failed, no duration.
                    updateProgressViews(pv.progress, null, p)
                    if (p >= 0) SingleCompressService.updateProgress(p)
                }
            },
            { ok, msg ->
                runOnUiThread {
                    // (v0.1.277 V-M1): generation check FIRST — a
                    // stale onDone must not clear singleRunActive
                    // (a NEW run's double-tap guard) or hide its
                    // notification.
                    if (runGen != singleRunGeneration) return@runOnUiThread
                    singleRunActive = false
                    pv.progress.visibility = View.GONE
                    hideSingleCompressNotification()
                    if (ok && out.exists() && out.length() > 0) {
                        // v0.1.199: NO direct save — result screen
                        // first (preview + Save), like Convert.
                        notifyEncodeDoneIfBackground("Audio extracted", "Tap to view your result")
                        showAudioResult(out, fmt)
                    } else {
                        // V-M3: a failure was status-line-only.
                        pv.status.text = "Failed: $msg"
                        toast("Audio extract failed: $msg")
                    }
                }
            }
        )
    }

    /** Video to Audio result (v0.1.199): audio info card + in-app
     * audio preview (Media3 ExoPlayer: play/pause + SeekBar +
     * current/total time) + Save (ONLY Save publishes) + Back
     * (returns to the audio options with the same video/settings).
     * Same professional pattern as the Convert result screen. */
    private fun showAudioResult(out: File, fmt: VideoToolsEngine.AudioFormat) {
        val content = newFixedToolOverlay("Result")
        val durationMs = probeInfo?.durationMs ?: 0L
        // Audio info card: purple music-note icon + name + format • size • duration.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val icon = TextView(this).apply {
            text = "♪"
            textSize = 34f
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.parseColor("#7E57C2")))
            }
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        }
        card.addView(icon)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) }
        }
        val name = TextView(this).apply {
            // V-M5: show the name the file WILL be saved as
            // (cleanSaveName), not the internal temp filename.
            text = cleanSaveName(out)
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val meta = TextView(this).apply {
            text = "${fmt.label}  •  ${FileUtils.formatSize(out.length())}  •  ${formatDuration(durationMs)}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        info.addView(name)
        info.addView(meta)
        card.addView(info)
        content.addView(card)
        // Player card: round play/pause button + SeekBar + times.
        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val playBtn = TextView(this).apply {
            text = "▶"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(pinkDark))
            }
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }
        playerCard.addView(playBtn)
        val seekCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(16) }
        }
        val seek = SeekBar(this).apply {
            max = durationMs.toInt().coerceAtLeast(1)
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val tvCur = TextView(this).apply {
            text = formatClock(0L)
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTotal = TextView(this).apply {
            text = formatClock(durationMs)
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        }
        timeRow.addView(tvCur)
        timeRow.addView(tvTotal)
        seekCol.addView(seek)
        seekCol.addView(timeRow)
        playerCard.addView(seekCol)
        content.addView(playerCard)
        val note = TextView(this).apply {
            text = "Preview the audio, then press Save."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        content.addView(note)
        // ExoPlayer for the audio preview (Media3 is already a
        // dependency — there is no MediaPlayer anywhere in the app).
        val player = ExoPlayer.Builder(this).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(out)))
            playWhenReady = false
            prepare()
        }
        audioResultPlayer = player
        var userSeeking = false
        val tickHandler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (audioResultPlayer == null) return
                try {
                    val pos = player.currentPosition
                    if (!userSeeking) seek.progress = pos.toInt().coerceIn(0, seek.max)
                    tvCur.text = formatClock(pos)
                    playBtn.text = if (player.isPlaying) "❚❚" else "▶"
                } catch (_: Throwable) {
                }
                tickHandler.postDelayed(this, 500)
            }
        }
        audioResultTick = tick
        audioResultHandler = tickHandler
        tickHandler.post(tick)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    val d = player.duration
                    if (d > 0) {
                        seek.max = d.toInt()
                        tvTotal.text = formatClock(d)
                    }
                } else if (state == Player.STATE_ENDED) {
                    try {
                        player.seekTo(0)
                        player.pause()
                    } catch (_: Throwable) {
                    }
                    playBtn.text = "▶"
                }
            }
        })
        playBtn.setOnClickListener {
            try {
                if (player.isPlaying) player.pause() else player.play()
                playBtn.text = if (player.isPlaying) "❚❚" else "▶"
            } catch (_: Throwable) {
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvCur.text = formatClock(p.toLong())
                    try {
                        player.seekTo(p.toLong())
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onStartTrackingTouch(s: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(s: SeekBar?) {
                userSeeking = false
            }
        })
        // Spacer pins Back + Save to the bottom.
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        })
        val backBtn = popupPillButton("Back", false) {
            showAudioScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            )
        }
        content.addView(backBtn)
        val saveBtn = actionButton("Save") {
            saveVideoAndShow(out, "Music/Femilaa", fmt.label, fmt.mime, MediaStoreSaver.Kind.AUDIO)
        }
        content.addView(saveBtn)
    }

    // ------------------------------------------------------------------
    // Video Cutter — timeline + handles (SeekBar + Set Start/End),
    // stream copy (no re-encode). Splitter lives inside Cutter.
    // ------------------------------------------------------------------

    private var cutStartMs = 0L
    private var cutEndMs = 0L

    private fun showCutterScreen() {
        // v0.1.200: FIXED screen (no ScrollView) — everything on
        // ONE screen: compact file card, FLEXIBLE preview (weight
        // 1, fills the screen — v0.1.213, no empty space), 96dp
        // timeline, Start/Clip/End row, Cut Clip right below the
        // content. The Split row was REMOVED (user 2026-11-28).
        // v0.1.213 (user 2026-12-01 07:37 IST): the weight-1
        // spacer that pinned "Cut Clip" to the bottom is GONE —
        // it was the empty space. The flexible preview now
        // absorbs the space instead.
        val content = newFixedToolOverlay("Video Cutter")
        val card = fileInfoCard()
        (card.getChildAt(0) as? TextView)?.let {
            it.maxLines = 1
            it.ellipsize = android.text.TextUtils.TruncateAt.END
        }
        content.addView(card)
        val durationMs = probeInfo?.durationMs ?: 0L
        cutStartMs = 0L
        cutEndMs = durationMs
        // Preview — FLEXIBLE height (v0.1.213, user 2026-12-01
        // 07:37 IST): "Space management crt aa panitu, Empty space
        // a ilama." The preview was a fixed 300dp and a weight-1
        // spacer below pushed "Cut Clip" to the bottom, leaving a
        // big EMPTY gap between "Ready" and the button. Now the
        // preview itself takes weight 1 and grows to fill the
        // screen, so there is no empty space anywhere — Preview,
        // a little space, Play/Reset, a little space, timeline,
        // times, then Cut Clip right below. Minimum 240dp so it
        // never collapses on short screens. Tap toggles
        // play/pause in place.
        val preview = ExoVideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
            minimumHeight = dp(240)
        }
        inputUri?.let { preview.setVideoURI(it) }
        content.addView(preview)
        activeVideoViews.add(preview)
        // Professional controls (v0.1.201, user 2026-11-28): a
        // control row between the preview and the timeline — the
        // gap above it is the space the user asked for. Play/Pause
        // + Reset only (user 2026-11-28 19:03 IST: the live time
        // next to Play is removed — the Start/Clip/End row below
        // the timeline already shows the times).
        val playBtn = PlayPauseButton(this).apply {
            isClickable = true
            isFocusable = true
            // v0.1.213 (user 2026-12-01 07:33 IST): 56dp was too
            // big ("Size perusa iruku... Need Perfect size and
            // place"). Now 48dp — the standard touch target,
            // compact and professional.
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        fun refreshPlayState() {
            try {
                playBtn.playing = preview.isPlaying()
            } catch (_: Throwable) {
            }
        }
        // v0.1.213 (user 2026-12-01 07:31 IST): Reset was a small
        // pill (~34dp tall) next to the Play circle — the mismatch
        // made the row look "worst". Now the Reset pill is the SAME
        // height as Play with its text vertically centred, so the
        // two controls sit perfectly aligned in one professional
        // row. Reset is used ONLY here.
        // v0.1.213 (user 2026-12-01 07:33 IST): 56dp was too big
        // ("Size perusa iruku"). Both buttons are now 48dp.
        fun cutterPill(label: String, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.femilaa_text))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(24).toFloat()
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                }
                setPadding(dp(20), dp(8), dp(20), dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginStart = dp(8) }
            }
        }
        // Reset gets its real listener below (after trimView and
        // refreshTimes exist); the empty lambda is replaced there.
        val resetBtn = cutterPill("Reset") {}
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        // (The Play / preview tap listeners are set AFTER trimView
        // is created below — v0.1.214 range-play needs trimView for
        // the cut range, and trimView is declared later.)
        controlsRow.addView(playBtn)
        // v0.1.213 (user 2026-12-01 07:35 IST): "Okk, play button
        // Left end laa.. Reset button right end la place
        // panitalam." A weight-1 spacer between Play and Reset
        // pushes Reset to the RIGHT end while Play stays at the
        // LEFT end. Both are 48dp (approved 07:35 IST).
        val controlsSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        }
        controlsRow.addView(controlsSpacer)
        controlsRow.addView(resetBtn)
        content.addView(controlsRow)
        // (The preview tap listener is set AFTER trimView is
        // created below — v0.1.214 range-play, same reason as Play.)
        // Timeline with drag handles (v0.1.198 Fix 6).
        val trimView = VideoTrimView(this).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
            this.durationMs = durationMs
            startMs = 0L
            endMs = durationMs
        }
        // v0.1.237 (user 2026-12-02 15:44 IST): "Video Cutter Tool
        // la antha Moving timeline white bar work yae aagala...
        // Better remove that and ensure smooth play." The white
        // playhead bar is REMOVED entirely (it never moved on the
        // phone, despite the v0.1.214/215/216 fixes). Play stays
        // smooth: range-play still plays only the selected portion
        // and auto-pauses at the cut end (playPoll below, no
        // playhead updates). The timeline keeps its thumbnails +
        // dim + handles only.
        val trimWrap = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(96)
            ).apply { topMargin = dp(8) }
        }
        trimWrap.addView(trimView)
        content.addView(trimWrap)
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val tvStart = TextView(this).apply {
            text = "Start  00:00"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvClip = TextView(this).apply {
            text = "Clip  ${formatClock(durationMs)}"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvEnd = TextView(this).apply {
            text = "End  ${formatClock(durationMs)}"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeRow.addView(tvStart)
        timeRow.addView(tvClip)
        timeRow.addView(tvEnd)
        content.addView(timeRow)
        fun refreshTimes() {
            tvStart.text = "Start  ${formatClock(cutStartMs)}"
            tvClip.text = "Clip  ${formatClock(cutEndMs - cutStartMs)}"
            tvEnd.text = "End  ${formatClock(cutEndMs)}"
        }
        // Range-play polling (v0.1.214): a Handler that checks the
        // playback position every 33ms while the video plays and
        // auto-pauses at the cut end. v0.1.237: the playhead is
        // REMOVED (user 2026-12-02) — the poll now only watches
        // for the cut end, so it is cheap and causes no lag.
        // Defined here (before the Reset listener) because Reset
        // calls stopPlayPoll(). The Runnable stops itself when
        // playback pauses, so no leak if the screen closes.
        val playHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val playPoll = object : Runnable {
            override fun run() {
                try {
                    if (!preview.isPlaying()) return
                    val pos = preview.currentPosition.toLong()
                    if (pos >= cutEndMs) {
                        // Reached the end of the selected portion:
                        // pause and rewind to the cut start, so the
                        // next Play starts from the cut start again.
                        preview.pause()
                        preview.seekTo(cutStartMs.toInt())
                        refreshPlayState()
                        return
                    }
                    playHandler.postDelayed(this, 33L)
                } catch (_: Throwable) {
                }
            }
        }
        fun stopPlayPoll() {
            try {
                playHandler.removeCallbacks(playPoll)
            } catch (_: Throwable) {
            }
        }
        // Reset (control row): full video again — handles back to
        // the ends, preview back to 0, times refreshed.
        // v0.1.214: also stops range-play polling.
        resetBtn.setOnClickListener {
            try {
                stopPlayPoll()
                if (preview.isPlaying()) preview.pause()
                trimView.startMs = 0L
                trimView.endMs = durationMs
                cutStartMs = 0L
                cutEndMs = durationMs
                refreshTimes()
                preview.seekTo(0)
                refreshPlayState()
            } catch (_: Throwable) {
            }
        }
        trimView.onRangeChanged = { s, e ->
            cutStartMs = s
            cutEndMs = e
            refreshTimes()
            try {
                preview.seekTo(s.toInt())
            } catch (_: Throwable) {
            }
        }
        // ---- Range-play (v0.1.214, user 2026-12-01 07:56 IST,
        // screenshot 37405_27_eost.jpg) ----
        // "Play la issue video play pana auto va full video um play
        // aaguthu, it's too poor, Time line la Entha portion choose
        // pani irukomo adhu matu tha play aagaanum crt aa.. Kindly
        // refer professional apps." So Play now plays ONLY the
        // selected portion (cutStartMs..cutEndMs) and auto-pauses
        // at the end. v0.1.237: the travelling white playhead line
        // is REMOVED (user 2026-12-02 — it never moved on the
        // phone). The preview tap does the same as the Play button.
        // (playHandler / playPoll / stopPlayPoll are defined ABOVE
        // the Reset listener — the Reset listener calls
        // stopPlayPoll, so it must be declared first. togglePlay
        // and the tap listeners are set here, after trimView and
        // onRangeChanged exist.)
        fun togglePlay() {
            try {
                if (preview.isPlaying()) {
                    preview.pause()
                    stopPlayPoll()
                } else {
                    // Start from the cut start (not from wherever
                    // the video happens to be) and play only to
                    // the cut end.
                    preview.seekTo(cutStartMs.toInt())
                    preview.start()
                    // 33ms poll watches for the cut end so Play
                    // auto-pauses there (see the poll loop above).
                    playHandler.postDelayed(playPoll, 33L)
                }
                refreshPlayState()
            } catch (_: Throwable) {
            }
        }
        playBtn.setOnClickListener { togglePlay() }
        preview.setOnClickListener { togglePlay() }
        // Timeline thumbnails — extracted in the background; the
        // timeline stays usable (grey strip) until they arrive.
        Thread {
            try {
                val input = inputFile
                if (input != null && durationMs > 0) {
                    val thumbDir = protectResult(File(cacheDir, "femilaa_trim_${System.currentTimeMillis()}")).apply { mkdirs() }
                    VideoToolsEngine.extractThumbnails(input.absolutePath, thumbDir, 8, durationMs) { files ->
                        runOnUiThread {
                            try {
                                val bmps = files.mapNotNull { f ->
                                    try {
                                        BitmapFactory.decodeFile(f.absolutePath)
                                    } catch (_: Throwable) {
                                        null
                                    }
                                }
                                if (bmps.isNotEmpty()) {
                                    overlayBitmaps.addAll(bmps)
                                    trimView.setThumbnails(bmps)
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()
        val pv = addProgressViews(content)
        // v0.1.214 (user 2026-12-01 07:56 IST): "bottom Ready text
        // vendam." The "Ready" status line is hidden — the Cutter
        // is clean without it. runCut() makes it VISIBLE again
        // when cutting starts, so "Cutting clip..." / "Done" /
        // "Failed" still show. EXCEPT when the probe failed
        // (v0.1.260, audit L-V3): the video's length is unknown
        // (cutEndMs = 0), cutting is impossible, and "End must be
        // after Start" explains nothing — so the reason stays visible.
        if (durationMs <= 0) {
            pv.status.text = "Couldn't read this video's length — cutting isn't possible for this video"
            pv.status.visibility = View.VISIBLE
        } else {
            pv.status.visibility = View.GONE
        }
        // v0.1.213 (user 2026-12-01 07:37 IST): the weight-1
        // spacer that pinned "Cut Clip" to the bottom is REMOVED
        // — it WAS the empty space (a big white gap between
        // "Ready" and the button). The flexible preview above now
        // absorbs the space, so "Cut Clip" sits right below the
        // content with no empty gap.
        val cutBtn = actionButton("Cut Clip") {
            if (durationMs <= 0) {
                // v0.1.260 (audit L-V3): probe failed — no length, no cut.
                toast("Couldn't read this video's length — cutting isn't possible for this video")
                return@actionButton
            }
            if (cutEndMs <= cutStartMs) {
                toast("End must be after Start")
                return@actionButton
            }
            runCut(pv)
        }
        content.addView(cutBtn)
    }

    private fun runCut(pv: ProgressViews) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // V-H2: a double-tapped Cut must not start two encodes.
        if (singleRunActive) return
        singleRunActive = true
        // v0.1.214: the status line is hidden in the Cutter until
        // cutting starts (the user does not want a "Ready" line) —
        // make it VISIBLE here so "Cutting clip..." / "Done" /
        // "Failed" still show.
        pv.status.visibility = View.VISIBLE
        pv.progress.visibility = View.VISIBLE
        pv.status.text = "Cutting clip ${formatClock(cutStartMs)} – ${formatClock(cutEndMs)}…"
        pv.result.text = ""
        // V-H5: the Cutter had NO running notification and NO
        // foreground service — a long cut started, then the user
        // switched apps, could be killed mid-cut with no signal.
        // Same protection as the other tools now.
        showSingleCompressNotification("Cutting clip…")
        val out = protectResult(File(cacheDir, "femilaa_cut_${System.currentTimeMillis()}.mp4"))
        val durationMs = probeInfo?.durationMs ?: 0L
        // v0.1.270 (C1): capture the run generation — if the user
        // leaves mid-cut, onDone must not open the result screen
        // over the menu.
        val runGen = singleRunGeneration
        VideoToolsEngine.cut(
            input.absolutePath, out.absolutePath, cutStartMs, cutEndMs, durationMs,
            { p ->
                runOnUiThread {
                    // V-M2: -1 = probe failed, no duration.
                    updateProgressViews(pv.progress, null, p)
                    if (p >= 0) SingleCompressService.updateProgress(p)
                }
            },
            { ok, msg ->
                runOnUiThread {
                    // (v0.1.277 V-M1): generation check FIRST — a
                    // stale onDone must not clear singleRunActive
                    // (a NEW run's double-tap guard) or hide its
                    // notification.
                    if (runGen != singleRunGeneration) return@runOnUiThread
                    singleRunActive = false
                    hideSingleCompressNotification()
                    pv.progress.visibility = View.GONE
                    if (ok && out.exists() && out.length() > 0) {
                        // V-H5: done notification, like Audio/Crop.
                        notifyEncodeDoneIfBackground("Clip cut", "Tap to view your result")
                        // v0.1.260 (audit H3, user 2026-12-04 11:46 IST:
                        // "cutter la, auto save not allow... professional
                        // preview and save"): Cut used to save straight
                        // to Movies/Femilaa with no preview and no Save
                        // tap — the one video tool breaking the
                        // preview-first / save-only-on-Save-tap rule.
                        // Now it opens a result screen first, like
                        // Quick/Advanced; Save is the only saver.
                        pv.status.text = "Done — see the preview"
                        pv.result.text = "Clip: ${FileUtils.formatSize(out.length())}"
                        showCutResult(out)
                    } else {
                        // V-M3: a failure was status-line-only.
                        pv.status.text = "Failed: $msg"
                        toast("Cut failed: $msg")
                    }
                }
            }
        )
    }

    /** Cut result — professional preview + Save (v0.1.260, audit H3).
     * Same pattern as Quick/Advanced: preview + Play + card + Back /
     * Save. No auto-save — Save is the only saver. */
    private fun showCutResult(out: File) {
        val after = out.length()
        // Fixed screen: flexible preview absorbs leftover height,
        // Back/Save row pinned to the bottom — no empty bottom.
        val content = newFixedToolOverlay("Result")
        val preview = ExoVideoView(this).apply {
            // Flexible preview (weight 1, min 180dp): tall screens
            // grow the preview instead of leaving dead space
            // below the Back/Save row. FIT aspect, never stretched.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
            minimumHeight = dp(180)
        }
        preview.setVideoURI(Uri.fromFile(out))
        // Tap the preview to play / pause in place (same as the
        // Cutter + Quick / Advanced header previews). Without
        // this the frame was static and tapping it did nothing,
        // so it looked broken half the time.
        preview.setOnClickListener {
            try {
                if (preview.isPlaying()) preview.pause() else preview.start()
            } catch (_: Throwable) {
            }
        }
        content.addView(preview)
        activeVideoViews.add(preview)
        val playBtn = popupPillButton("▶  Play preview", false) {
            showFullScreenPlayer(Uri.fromFile(out))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(12) }
        }
        content.addView(playBtn)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val sizes = TextView(this).apply {
            text = "Cut clip  •  ${formatClock(cutEndMs - cutStartMs)}"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
        }
        val detail = TextView(this).apply {
            text = "${FileUtils.formatSize(after)}  •  ${formatClock(cutStartMs)} – ${formatClock(cutEndMs)}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(sizes)
        card.addView(detail)
        content.addView(card)
        // Pinned bottom row: Back (outline) / Save (filled pink),
        // equal weight, 52dp — same professional style everywhere.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val backBtn = popupPillButton("Back", false) {
            showCutterScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                .apply { marginEnd = dp(6) }
        }
        val saveBtn = popupPillButton("Save", true) {
            saveVideoAndShow(out, "Movies/Femilaa", "MP4", "video/mp4")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                .apply { marginStart = dp(6) }
        }
        bottom.addView(backBtn)
        bottom.addView(saveBtn)
        content.addView(bottom)
    }



    // ------------------------------------------------------------------
    // Custom Thumbnail — pick a frame, set it as the video cover.
    // ------------------------------------------------------------------

    private var thumbFrameFile: File? = null
    private var thumbFrameMs = 1000L

    private fun showThumbnailScreen() {
        // v0.1.199: FIXED screen (no ScrollView) — everything on
        // ONE screen: compact file card, 150dp preview, SeekBar +
        // "Frame at", compact source cards, YOUR THUMBNAIL as a
        // SMALL square beside the Capture pill + "Ready" status,
        // "Set as Cover & Save" pinned bottom.
        val content = newFixedToolOverlay("Custom Thumbnail")
        val card = fileInfoCard()
        (card.getChildAt(0) as? TextView)?.let {
            it.maxLines = 1
            it.ellipsize = android.text.TextUtils.TruncateAt.END
        }
        content.addView(card)
        val durationMs = probeInfo?.durationMs ?: 0L
        thumbFrameFile = null
        thumbFrameMs = (durationMs / 4).coerceAtLeast(0L)
        val preview = ExoVideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(150)
            ).apply { topMargin = dp(12) }
        }
        inputUri?.let { preview.setVideoURI(it) }
        content.addView(preview)
        activeVideoViews.add(preview)
        val seek = SeekBar(this).apply {
            max = durationMs.toInt().coerceAtLeast(1)
            progress = thumbFrameMs.toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        content.addView(seek)
        val timeLabel = TextView(this).apply {
            text = "Frame at ${formatClock(thumbFrameMs)}"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        content.addView(timeLabel)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                thumbFrameMs = p.toLong()
                timeLabel.text = "Frame at ${formatClock(thumbFrameMs)}"
                if (fromUser) {
                    try {
                        preview.seekTo(p)
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        // CHOOSE THUMBNAIL — two sources (v0.1.198 Fix 7).
        content.addView(sectionLabel("CHOOSE THUMBNAIL"))
        var thumbSource = 0 // 0 From Video, 1 From Gallery
        val sourceCards = mutableListOf<FrameLayout>()
        fun paintSourceCards() {
            for (i in sourceCards.indices) {
                val sel = i == thumbSource
                sourceCards[i].background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    if (sel) {
                        setColor(AppTheme.bg(pinkCard))
                        setStroke(dp(2), AppTheme.border(pinkBorder))
                    } else {
                        setColor(AppTheme.bg(Color.WHITE))
                        setStroke(dp(1), AppTheme.border(Color.parseColor("#CFD8DC")))
                    }
                }
            }
        }
        fun sourceCard(icon: String, title: String, sub: String, isNew: Boolean): FrameLayout {
            val card = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(104), 1f)
                isClickable = true
                isFocusable = true
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            col.addView(TextView(this).apply {
                text = icon
                textSize = 26f
                gravity = Gravity.CENTER
                setTextColor(AppTheme.text(pinkDark))
            })
            col.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.femilaa_text))
                setPadding(0, dp(4), 0, 0)
            })
            col.addView(TextView(this).apply {
                text = sub
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.femilaa_text_secondary))
            })
            card.addView(col)
            if (isNew) {
                val badge = TextView(this).apply {
                    text = "NEW"
                    textSize = 10f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(AppTheme.text(Color.WHITE))
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(9).toFloat()
                        setColor(getColor(R.color.femilaa_success))
                    }
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.END
                        setMargins(0, dp(6), dp(6), 0)
                    }
                }
                card.addView(badge)
            }
            sourceCards.add(card)
            return card
        }
        val cardsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val cardVideo = sourceCard("▶", "From Video", "Capture a frame", false)
        val cardGallery = sourceCard("🖼", "From Gallery", "Pick any photo", true)
        (cardVideo.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        (cardGallery.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
        cardsRow.addView(cardVideo)
        cardsRow.addView(cardGallery)
        content.addView(cardsRow)
        // YOUR THUMBNAIL — SMALL square preview (80dp) beside the
        // "Capture This Frame" pill + status (v0.1.199). The old
        // full-width 180dp preview is gone.
        content.addView(sectionLabel("YOUR THUMBNAIL"))
        val thumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val framePreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(80))
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(getColor(R.color.femilaa_outline))
                cornerRadius = dp(12).toFloat()
            }
            clipToOutline = true
        }
        thumbRow.addView(framePreview)
        // Progress views: the progress bar stays hidden in the
        // content (0 height); the status lives in the right column
        // under the Capture pill ("Ready"); the result line sits
        // below the row, hidden until a cover is set.
        val pv = progressViews()
        content.addView(pv.progress)
        val thumbCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) }
        }
        val captureBtn = popupPillButton("Capture This Frame", false) {
            runCaptureFrame(pv, framePreview)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            )
        }
        thumbCol.addView(captureBtn)
        pv.status.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        thumbCol.addView(pv.status)
        thumbRow.addView(thumbCol)
        content.addView(thumbRow)
        pv.result.visibility = View.GONE
        content.addView(pv.result)
        // Spacer pins "Set as Cover & Save" to the bottom.
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        })
        val saveBtn = actionButton("Set as Cover & Save") {
            runAttachCover(pv)
        }
        content.addView(saveBtn)
        // Gallery pick (v0.1.198 Fix 7): copy to cache, SCALE to
        // the video's size (attachCover does no scaling — a raw
        // 12 MP photo would bloat the MP4), then use it as the cover.
        fun pickGalleryImage(preview: ImageView, pv: ProgressViews) {
            singleImageCallback = { uri ->
                Thread {
                    try {
                        val picked = FileUtils.copyUriToCache(
                            this, uri, "femilaa_cover_pick_${System.currentTimeMillis()}.jpg"
                        )
                        if (picked == null) {
                            runOnUiThread { toast("Could not read that photo") }
                            return@Thread
                        }
                        val vw = probeInfo?.width ?: 0
                        val vh = probeInfo?.height ?: 0
                        val maxEdge = if (vw > 0 && vh > 0) Math.max(vw, vh) else 1080
                        var scaled: File? = null
                        try {
                            val bmp = BitmapFactory.decodeFile(picked.absolutePath)
                            if (bmp != null) {
                                val longEdge = Math.max(bmp.width, bmp.height)
                                val out = protectResult(File(cacheDir, "femilaa_cover_scaled_${System.currentTimeMillis()}.jpg"))
                                if (longEdge <= maxEdge) {
                                    java.io.FileOutputStream(out).use {
                                        bmp.compress(Bitmap.CompressFormat.JPEG, 90, it)
                                    }
                                } else {
                                    val scale = maxEdge.toFloat() / longEdge.toFloat()
                                    val nw = (bmp.width * scale).toInt().coerceAtLeast(2)
                                    val nh = (bmp.height * scale).toInt().coerceAtLeast(2)
                                    val small = Bitmap.createScaledBitmap(bmp, nw, nh, true)
                                    java.io.FileOutputStream(out).use {
                                        small.compress(Bitmap.CompressFormat.JPEG, 90, it)
                                    }
                                    small.recycle()
                                }
                                bmp.recycle()
                                scaled = out
                            }
                        } catch (_: Throwable) {
                            scaled = null
                        }
                        val result = scaled
                        runOnUiThread {
                            if (result != null && result.exists()) {
                                thumbFrameFile = result
                                try {
                                    val bmp = BitmapFactory.decodeFile(result.absolutePath)
                                    if (bmp != null) {
                                        overlayBitmaps.add(bmp)
                                        preview.setImageBitmap(bmp)
                                    }
                                } catch (_: Throwable) {
                                }
                                pv.status.text = "Photo picked — tap Set as Cover & Save"
                            } else {
                                toast("Could not read that photo")
                            }
                        }
                    } catch (_: Throwable) {
                        runOnUiThread { toast("Could not read that photo") }
                    }
                }.start()
            }
            pickerFlowActive = true
            pickSingleImage.launch("image/*")
        }
        // Source selection.
        paintSourceCards()
        cardVideo.setOnClickListener {
            thumbSource = 0
            paintSourceCards()
            captureBtn.visibility = View.VISIBLE
        }
        cardGallery.setOnClickListener {
            thumbSource = 1
            paintSourceCards()
            captureBtn.visibility = View.GONE
            pickGalleryImage(framePreview, pv)
        }
    }

    private fun runCaptureFrame(pv: ProgressViews, framePreview: ImageView) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // V-H2: a double-tapped Capture must not start two extracts.
        if (singleRunActive) return
        singleRunActive = true
        // (v0.1.277 L-2): Capture had NO running notification —
        // same protection as Cutter / Attach now (hidden in onDone
        // below, in every path; same 4102 / "femilaa_compress"
        // channel via showSingleCompressNotification).
        showSingleCompressNotification("Capturing frame…")
        pv.status.text = "Capturing frame at ${formatClock(thumbFrameMs)}…"
        val frame = protectResult(File(cacheDir, "femilaa_frame_${System.currentTimeMillis()}.jpg"))
        // v0.1.270 (C1): capture the run generation — if the user
        // leaves mid-capture, onDone must not set thumbFrameFile
        // (a discarded run's frame must not be reused later).
        val runGen = singleRunGeneration
        VideoToolsEngine.extractFrame(
            input.absolutePath, frame.absolutePath, thumbFrameMs
        ) { ok, msg ->
            runOnUiThread {
                // (v0.1.277 V-M1): generation check FIRST — a
                // stale onDone must not clear singleRunActive (a
                // NEW run's double-tap guard).
                if (runGen != singleRunGeneration) return@runOnUiThread
                singleRunActive = false
                hideSingleCompressNotification()
                if (ok && frame.exists() && frame.length() > 0) {
                    thumbFrameFile = frame
                    try {
                        val bmp = BitmapFactory.decodeFile(frame.absolutePath)
                        if (bmp != null) {
                            overlayBitmaps.add(bmp)
                            framePreview.setImageBitmap(bmp)
                            framePreview.visibility = View.VISIBLE
                        }
                    } catch (_: Throwable) {
                    }
                    pv.status.text = "Frame captured — tap Set as Cover & Save"
                    // (v0.1.277 L-2): done notification, like Cut /
                    // Attach (posted only when backgrounded).
                    notifyEncodeDoneIfBackground("Frame captured", "Tap to set it as cover")
                } else {
                    // V-M3: a failure was status-line-only.
                    pv.status.text = "Failed: $msg"
                    toast("Frame capture failed: $msg")
                }
            }
        }
    }

    private fun runAttachCover(pv: ProgressViews) {
        val input = inputFile ?: return
        val cover = thumbFrameFile
        if (cover == null || !cover.exists()) {
            // v0.1.198 Fix 7: two sources now (video frame or
            // gallery photo) — the prompt names neither.
            toast("Choose a thumbnail first")
            return
        }
        if (!engineGuard()) return
        // V-H2: a double-tapped Save must not start two encodes.
        if (singleRunActive) return
        singleRunActive = true
        pv.status.text = "Setting cover…"
        // V-H5: Attach had NO running notification and NO
        // foreground service — same protection as the other tools.
        showSingleCompressNotification("Setting cover…")
        val out = protectResult(File(cacheDir, "femilaa_cover_${System.currentTimeMillis()}.mp4"))
        // v0.1.270 (C1): capture the run generation — if the user
        // leaves mid-save, onDone must NOT save the discarded
        // cover (saveVideoAndShow publishes to Movies/Femilaa).
        val runGen = singleRunGeneration
        VideoToolsEngine.attachCover(
            input.absolutePath, cover.absolutePath, out.absolutePath
        ) { ok, msg ->
            runOnUiThread {
                // (v0.1.277 V-M1): generation check FIRST — a
                // stale onDone must not clear singleRunActive (a
                // NEW run's double-tap guard) or hide its
                // notification.
                if (runGen != singleRunGeneration) return@runOnUiThread
                singleRunActive = false
                hideSingleCompressNotification()
                if (ok && out.exists() && out.length() > 0) {
                    var thumbBmp: Bitmap? = null
                    try {
                        thumbBmp = BitmapFactory.decodeFile(cover.absolutePath)
                        if (thumbBmp != null) overlayBitmaps.add(thumbBmp)
                    } catch (_: Throwable) {
                    }
                    // V-H4: the "saved" status + done notification
                    // are set ONLY inside the save callback below —
                    // saveVideoAndShow can still fail, and a
                    // premature "Done — saved" would be false.
                    saveVideoAndShow(out, "Movies/Femilaa", "MP4", "video/mp4", thumbBitmap = thumbBmp) { savedOk ->
                        if (savedOk) {
                            pv.status.text = "Done — saved to Movies/Femilaa"
                            // v0.1.199: the result line is GONE in the fixed
                            // Thumbnail layout until a cover is set.
                            pv.result.visibility = View.VISIBLE
                            // v0.1.364 (M10): msg carries the
                            // dropped/converted-track disclosure
                            // ("" when everything was kept).
                            pv.result.text = "Cover set: ${FileUtils.formatSize(out.length())}" +
                                if (msg.isNotBlank()) "\n$msg" else ""
                            if (msg.isNotBlank()) toast(msg)
                            notifyEncodeDoneIfBackground("Cover set", "Saved to Movies/Femilaa")
                        } else {
                            pv.status.text = "Done, but couldn't save"
                        }
                    }
                } else {
                    // V-M3: a failure was status-line-only.
                    pv.status.text = "Failed: $msg"
                    toast("Couldn't set cover: $msg")
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Video Crop — aspect presets + draggable frame (v0.1.200 rework:
    // the 12 social presets are gone; 8 aspect ratios in a
    // horizontal chip row, Free = full frame, no aspect lock).
    // ------------------------------------------------------------------

    private data class CropPreset(
        val name: String,
        val ratio: Float // width / height; 0 = Free (no aspect lock)
    )

    private val cropPresets = listOf(
        CropPreset("Free", 0f),
        CropPreset("1:1", 1f),
        CropPreset("16:9", 16f / 9f),
        CropPreset("9:16", 9f / 16f),
        CropPreset("4:5", 4f / 5f),
        CropPreset("4:3", 4f / 3f),
        CropPreset("3:2", 3f / 2f),
        CropPreset("21:9", 21f / 9f)
    )
    private var cropPresetIdx = 0 // default = Free (full frame)
    private var cropRect = intArrayOf(0, 0, 0, 0) // x, y, w, h in video pixels

    /** Tall preview height for the Crop/Rotate rework (v0.1.200):
     * the preview takes the available vertical space (screen height
     * minus the fixed chrome of a tool screen), capped at 520dp.
     * A post-layout fit pass grows/shrinks it to the exact fit. */
    private fun tallPreviewHeightDp(): Int {
        val dm = resources.displayMetrics
        val screenHdp = dm.heightPixels / dm.density
        return (screenHdp - 500f).toInt().coerceIn(280, 520)
    }

    private fun showCropScreen() {
        val content = newFixedToolOverlay("Video Crop")
        content.addView(fileInfoCard())
        // Fresh frame for this video (the rect is rebuilt when the
        // preview frame arrives — a stale rect from another video
        // must never be cropped).
        cropRect = intArrayOf(0, 0, 0, 0)
        // v0.1.200 rework: LARGE preview — the box sizes to the
        // video's aspect (no black bars) and takes the available
        // vertical space (tallPreviewHeightDp, refined by the fit
        // pass below). Falls back to a 320dp box when the size is
        // unknown.
        val vw = probeInfo?.width ?: 0
        val vh = probeInfo?.height ?: 0
        val maxBoxW = resources.displayMetrics.widthPixels - dp(32) // overlay side padding
        val maxBoxH = dp(tallPreviewHeightDp())
        val (boxW, boxH) = if (vw > 0 && vh > 0) {
            val ratio = vw.toFloat() / vh.toFloat()
            if (ratio >= maxBoxW.toFloat() / maxBoxH.toFloat()) {
                maxBoxW to (maxBoxW / ratio).toInt()
            } else {
                (maxBoxH * ratio).toInt() to maxBoxH
            }
        } else {
            maxBoxW to dp(320)
        }
        val previewBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(getColor(R.color.femilaa_outline))
                cornerRadius = dp(12).toFloat()
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(boxW, boxH).apply {
                topMargin = dp(12)
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        val cropView = VideoCropView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        previewBox.addView(cropView)
        content.addView(previewBox)
        // Output row — live crop size + the selected aspect chip.
        val outputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val outputLeft = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        outputLeft.addView(TextView(this).apply {
            text = "Output"
            textSize = 12f
            setTextColor(getColor(R.color.femilaa_text_secondary))
        })
        val outputValue = TextView(this).apply {
            text = if (vw > 0 && vh > 0) "$vw × $vh" else "—"
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        }
        outputLeft.addView(outputValue)
        outputRow.addView(outputLeft)
        val aspectChip = TextView(this).apply {
            text = cropPresets[cropPresetIdx].name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(pinkDark))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(2), AppTheme.border(pinkBorder))
            }
        }
        outputRow.addView(aspectChip)
        content.addView(outputRow)
        fun updateResult() {
            val preset = cropPresets[cropPresetIdx]
            val r = cropRect
            outputValue.text = if (r[2] > 0 && r[3] > 0) {
                "${r[2]} × ${r[3]}"
            } else if (vw > 0 && vh > 0) {
                "$vw × $vh"
            } else {
                "—"
            }
            aspectChip.text = preset.name
        }
        cropView.onFrameChanged = { x, y, cw, ch ->
            cropRect = intArrayOf(x, y, cw, ch)
            updateResult()
        }
        // Aspect presets — horizontal scrollable chip row.
        content.addView(sectionLabel("ASPECT RATIO"))
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chipsScroll.addView(chipsRow)
        content.addView(chipsScroll)
        val presetChips = mutableListOf<TextView>()
        fun paintPresetChips() {
            for ((i, c) in presetChips.withIndex()) setChipSelected(c, i == cropPresetIdx)
        }
        fun applyCropPreset() {
            val preset = cropPresets[cropPresetIdx]
            if (preset.ratio <= 0f) cropView.setFree() else cropView.setAspect(preset.ratio)
            updateResult()
        }
        for ((i, preset) in cropPresets.withIndex()) {
            val c = chip(preset.name, i == cropPresetIdx) {
                cropPresetIdx = i
                paintPresetChips()
                applyCropPreset()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            presetChips.add(c)
            chipsRow.addView(c)
        }
        val hint = TextView(this).apply {
            text = "Drag the frame to move  |  Drag a corner to resize"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        content.addView(hint)
        // Default preset = Free (full frame).
        applyCropPreset()
        // Extract one frame for the preview (background thread;
        // grey placeholder until it arrives).
        Thread {
            try {
                val input = inputFile
                val duration = probeInfo?.durationMs ?: 0L
                if (input != null && duration > 0) {
                    val frameFile = File(
                        cacheDir, "femilaa_crop_frame_${System.currentTimeMillis()}.jpg"
                    )
                    VideoToolsEngine.extractFrame(
                        input.absolutePath, frameFile.absolutePath, duration / 4
                    ) { ok, _ ->
                        runOnUiThread {
                            if (ok && frameFile.exists()) {
                                try {
                                    val bmp = BitmapFactory.decodeFile(frameFile.absolutePath)
                                    if (bmp != null) {
                                        overlayBitmaps.add(bmp)
                                        cropView.setImage(bmp)
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()
        val pv = addProgressViews(content)
        // Spacer pins "Crop & Save" to the bottom.
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        content.addView(spacer)
        val btn = actionButton("Crop & Save") { runCrop(pv) }
        content.addView(btn)
        // Fit pass: after layout, give the preview box ALL remaining
        // vertical space so the fixed screen fits exactly on any
        // phone (the initial tallPreviewHeightDp is only an estimate).
        content.post {
            val avail = content.height
            if (avail <= 0) return@post
            var used = 0
            for (i in 0 until content.childCount) {
                val ch = content.getChildAt(i)
                if (ch === previewBox || ch === spacer) continue
                val lp = ch.layoutParams as? LinearLayout.LayoutParams
                used += ch.height + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
            }
            val boxLp = previewBox.layoutParams as LinearLayout.LayoutParams
            var targetH = avail - used - boxLp.topMargin - boxLp.bottomMargin
            targetH = targetH.coerceIn(dp(200), dp(520))
            // Keep the video's aspect (no black bars); cap the width.
            val ratio = if (vw > 0 && vh > 0) vw.toFloat() / vh.toFloat() else 16f / 9f
            var newBoxW = (targetH * ratio).toInt()
            var newBoxH = targetH
            if (newBoxW > maxBoxW) {
                newBoxW = maxBoxW
                newBoxH = (newBoxW / ratio).toInt()
            }
            if (newBoxW != previewBox.width || newBoxH != previewBox.height) {
                previewBox.layoutParams = LinearLayout.LayoutParams(newBoxW, newBoxH).apply {
                    topMargin = dp(12)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                previewBox.requestLayout()
            }
        }
    }

    private fun runCrop(pv: ProgressViews) {
        val input = inputFile ?: return
        if (!engineGuard()) return
        // V-H2: a double-tapped Crop must not start two encodes.
        if (singleRunActive) return
        val preset = cropPresets[cropPresetIdx]
        val p = probeInfo
        val w = p?.width ?: 0
        val h = p?.height ?: 0
        val r = cropRect
        if (r[2] <= 0 || r[3] <= 0) {
            // The preview frame has not arrived yet.
            toast("Loading the video frame — please wait a moment")
            return
        }
        if (w <= 0 || h <= 0 || r[2] > w || r[3] > h ||
            r[0] + r[2] > w || r[1] + r[3] > h
        ) {
            toast("Could not read this video's size")
            return
        }
        if (r[2] == w && r[3] == h && r[0] == 0 && r[1] == 0) {
            toast("The frame already covers the whole video")
            return
        }
        // (v0.1.277 H-1): the 3 validations above run BEFORE the
        // flag is set — the old order set singleRunActive=true
        // first, so a failed validation left it true and every
        // later single-tool tap silently returned until the
        // overlay was dismissed. Same order as Rotate.
        singleRunActive = true
        pv.progress.visibility = View.VISIBLE
        pv.progress.progress = 0
        pv.status.text = if (preset.ratio <= 0f) {
            "Cropping ${r[2]}×${r[3]}…"
        } else {
            "Cropping to ${preset.name} (${r[2]}×${r[3]})…"
        }
        pv.result.text = ""
        // v0.1.245: notification during Crop (user 2026-12-02
        // 18:47 IST: notification in ALL tools).
        showSingleCompressNotification("Cropping video…")
        val out = protectResult(File(cacheDir, "femilaa_crop_${System.currentTimeMillis()}.mp4"))
        // v0.1.270 (C1): capture the run generation — if the user
        // leaves mid-crop, onDone must NOT save the discarded
        // crop (saveVideoAndShow publishes to Movies/Femilaa).
        val runGen = singleRunGeneration
        VideoToolsEngine.crop(
            input.absolutePath, out.absolutePath, r[2], r[3], r[0], r[1],
            { pr ->
                runOnUiThread {
                    // V-M2: -1 = probe failed, no duration.
                    updateProgressViews(pv.progress, null, pr)
                    if (pr >= 0) SingleCompressService.updateProgress(pr)
                }
            },
            { ok, msg ->
                runOnUiThread {
                    // (v0.1.277 V-M1): generation check FIRST — a
                    // stale onDone must not clear singleRunActive
                    // (a NEW run's double-tap guard) or hide its
                    // notification.
                    if (runGen != singleRunGeneration) return@runOnUiThread
                    singleRunActive = false
                    pv.progress.visibility = View.GONE
                    hideSingleCompressNotification()
                    if (ok && out.exists() && out.length() > 0) {
                        // V-H4: the status + done notification are
                        // set ONLY inside the save callback below —
                        // saveVideoAndShow can still fail, and a
                        // premature "Done — saved" would be false.
                        saveVideoAndShow(out, "Movies/Femilaa", "MP4", "video/mp4") { savedOk ->
                            if (savedOk) {
                                pv.status.text = "Done — saved to Movies/Femilaa"
                                pv.result.text = "Cropped: ${FileUtils.formatSize(out.length())}"
                                notifyEncodeDoneIfBackground("Crop complete", "Saved to Movies/Femilaa")
                            } else {
                                pv.status.text = "Done, but couldn't save"
                            }
                        }
                    } else {
                        // V-M3: a failure was status-line-only.
                        pv.status.text = "Failed: $msg"
                        toast("Crop failed: $msg")
                    }
                }
            }
        )
    }

    // --------------------------------------------------------------
    // Multi Compress — screens (v0.1.217). Plan v2, user Build
    // 2026-12-01 14:04 IST. Flow: Pick -> List (Back/Next) ->
    // Options (Apply To All / Per Video) -> Compress + Results
    // (ONE live list, side button = status).
    // --------------------------------------------------------------

    private fun multiCrfFor(quality: String): Int = when (quality) {
        "High" -> 23
        "Low" -> 33
        "Lowest" -> 38
        else -> 28 // Balanced (Smart uses multiSmartCrf instead)
    }

    /** Smart CRF for one video (v0.1.219, user 2026-12-01 16:39
     *  IST): "Smart ku.... Based on video, Edha oru value eduthu
     *  pananum, no need 3 times run." Pick ONE CRF based on the
     *  video's input bitrate, then run once (one encode, v0.1.224).
     *  A high-bitrate video has plenty to save at a moderate CRF;
     *  a low-bitrate video is already compressed, so it needs a
     *  stronger CRF to save anything meaningful. */
    private fun multiSmartCrf(item: MultiItem): Int {
        // v0.1.260 (audit H5): probe failed — duration unknown, so the
        // bitrate can't be computed. The old code coerced the duration
        // to 1s, making the bitrate look huge and forcing CRF 23 for
        // most files (a guess from a fake bitrate). Return Balanced
        // (28), the safe middle, instead of guessing.
        if (item.durationMs <= 0) return 28 // Balanced
        val durSec = (item.durationMs / 1000.0).coerceAtLeast(1.0)
        val bitrateKbps = (item.size * 8.0 / 1000.0) / durSec
        return when {
            bitrateKbps >= 3000 -> 23 // High
            bitrateKbps >= 1200 -> 28 // Balanced
            bitrateKbps >= 500 -> 33 // Low
            else -> 38 // Lowest
        }
    }

    private fun multiResTargetHeight(res: VideoCompressor.Resolution): Int = when (res) {
        VideoCompressor.Resolution.P1080 -> 1080
        VideoCompressor.Resolution.P720 -> 720
        VideoCompressor.Resolution.P480 -> 480
        else -> 0 // ORIGINAL
    }

    private fun multiEffectiveQuality(item: MultiItem): String = item.quality ?: multiQuality
    private fun multiEffectiveCodec(item: MultiItem): VideoCompressor.Codec = item.codec ?: multiCodec

    /** Effective resolution for one video, with the NO-upscale
     *  rule (single-video Fix 9, restored 2026-11-28): if the
     *  video is smaller than the target, keep ORIGINAL instead
     *  of upscaling (upscaling is not good). */
    private fun multiEffectiveRes(item: MultiItem): VideoCompressor.Resolution {
        val res = item.resolution ?: multiRes
        if (res == VideoCompressor.Resolution.ORIGINAL) return res
        val target = multiResTargetHeight(res)
        // v0.1.356: short-side cap — 1080p on 720x1280 is
        // really Original; label/summary must say so.
        val shortSide = if (item.width > 0 && item.height > 0) {
            minOf(item.width, item.height)
        } else item.height
        if (shortSide > 0 && target > 0 && shortSide < target) return VideoCompressor.Resolution.ORIGINAL
        return res
    }

    private fun multiResLabel(res: VideoCompressor.Resolution): String = when (res) {
        VideoCompressor.Resolution.ORIGINAL -> "Original"
        VideoCompressor.Resolution.P1080 -> "1080p"
        VideoCompressor.Resolution.P960 -> "960p"
        VideoCompressor.Resolution.P720 -> "720p"
        VideoCompressor.Resolution.P640 -> "640p"
        VideoCompressor.Resolution.P480 -> "480p"
        VideoCompressor.Resolution.P360 -> "360p"
        VideoCompressor.Resolution.P320 -> "320p"
        VideoCompressor.Resolution.P240 -> "240p"
    }

    private fun multiTotalSize(): Long = multiSnapshot().filter { !it.removed }.sumOf { if (it.size > 0) it.size else 0L }

    /** Snapshot copy of the queue for safe iteration — the
     *  worker, thumbnail and UI threads all read this list, so
     *  iterating the live list could throw ConcurrentModification. */
    private fun multiSnapshot(): List<MultiItem> = synchronized(multiItems) { multiItems.toList() }

    private fun multiCountText(): String {
        val n = multiSnapshot().count { !it.removed }
        return "$n video${if (n == 1) "" else "s"} • ${FileUtils.formatSize(multiTotalSize())}"
    }

    /** One-line effective settings for a row, e.g.
     *  "Balanced • 720p • H.264" + " • Custom" when any override
     *  is set on that video. */
    private fun multiSettingsSummary(item: MultiItem): String {
        val base = "${multiEffectiveQuality(item)} • ${multiResLabel(multiEffectiveRes(item))} • ${multiEffectiveCodec(item).name}"
        val custom = item.quality != null || item.resolution != null || item.codec != null
        return if (custom) "$base • Custom" else base
    }

    // ---- Picker ----

    private fun pickMultiThen(action: () -> Unit) {
        multiPickCallback = { uris -> multiAddUris(uris, action) }
        pickerFlowActive = true
        pickMultiVideos.launch("video/*")
    }

    /** Add picked videos to the queue: dedupe by source Uri,
     *  cap at 20 total, copy + probe on a background thread,
     *  then run [onAdded] on the UI thread. */
    private fun multiAddUris(uris: List<Uri>, onAdded: () -> Unit) {
        val existing = multiItems.map { it.sourceUri.toString() }.toSet()
        val fresh = mutableListOf<Uri>()
        var skippedDup = 0
        var skippedFull = 0
        for (uri in uris) {
            if (existing.contains(uri.toString()) || fresh.any { it.toString() == uri.toString() }) {
                skippedDup++
                continue
            }
            if (multiItems.size + fresh.size >= multiMaxBatch) {
                skippedFull++
                continue
            }
            fresh.add(uri)
        }
        if (fresh.isEmpty()) {
            if (skippedDup > 0) toast("Already in the queue")
            if (skippedFull > 0) toast("Batch is full — max $multiMaxBatch videos")
            onAdded()
            return
        }
        val loading = showCompressLoadingDialog("Preparing your videos…", "Loading videos…")
        Thread {
            try {
                for ((idx, uri) in fresh.withIndex()) {
                    val name = try { FileUtils.fileName(contentResolver, uri) } catch (_: Throwable) { "video" }
                    val ext = name.substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c.isLetterOrDigit() } } ?: "mp4"
                    // V-M9: copyUriToCache returns null when the
                    // stream is null / 0 bytes were copied — a
                    // 0-byte file must never join the queue (it
                    // only fails later with a cryptic FFmpeg error).
                    var itemStorageFull = false
                    val file: File? = try {
                        FileUtils.copyUriToCache(this, uri, "multi_input_${System.currentTimeMillis()}_$idx.$ext") {
                            itemStorageFull = true
                        }
                    } catch (t: Throwable) {
                        runOnUiThread { toast("Could not read $name: ${t.message ?: "unknown error"}") }
                        null
                    }
                    if (file == null || !file.exists() || file.length() <= 0L) {
                        // v0.1.364 (M12): storage-full is not
                        // "could not read" — say which it was.
                        if (itemStorageFull) {
                            runOnUiThread {
                                toast("Not enough storage for $name — free some space and try again")
                            }
                        } else if (file != null) {
                            runOnUiThread { toast("Could not read $name") }
                        }
                        continue
                    }
                    // v0.1.270 (C5): register the queue input
                    // in-use so cleanExpired cannot delete it
                    // mid-queue (unmarked when the item is removed
                    // or the activity is destroyed).
                    if (file.exists()) CacheManager.markInUse(file)
                    val probe = try { VideoToolsEngine.probe(file.absolutePath) } catch (_: Throwable) { null }
                    val item = MultiItem(
                        // v0.1.364 (M8): actual copied length,
                        // never the provider SIZE (cloud picks
                        // may omit it -> size 0/-1 made every
                        // result "Already optimized", unsaveable).
                        sourceUri = uri, file = file, name = name,
                        size = file.length(),
                        durationMs = probe?.durationMs ?: 0L,
                        width = probe?.width ?: 0, height = probe?.height ?: 0
                    )
                    synchronized(multiItems) { multiItems.add(item) }
                }
            } catch (t: Throwable) {
                runOnUiThread { toast("Could not read these videos: ${t.message ?: "unknown error"}") }
            }
            runOnUiThread {
                try { loading.dialog.dismiss() } catch (_: Throwable) { }
                if (skippedDup > 0) toast("$skippedDup already in the queue — skipped")
                if (skippedFull > 0) toast("Batch is full — max $multiMaxBatch videos")
                multiStartThumbThread()
                onAdded()
            }
        }.start()
    }

    // ---- Thumbnails (background, one at a time, FFmpeg
    // extractFrame at 25% duration, serialised with the encode
    // lock so a thumbnail never runs during a compress). ----

    private var multiThumbThread: Thread? = null
    private var multiThumbAlive = false

    // v0.1.232: thumbnail via Android's built-in
    // MediaMetadataRetriever — no FFmpeg, no engine lock, so it
    // runs IN PARALLEL with an encode. The old thread slept while
    // the worker was alive, so videos added via + Add mid-compress
    // showed a grey placeholder until the whole queue finished.
    // Returns a ~170px-wide downsampled bitmap, or null if the
    // retriever cannot read this video (caller falls back to
    // FFmpeg extractFrame).
    private fun multiThumbViaRetriever(file: File, atMs: Long): Bitmap? {
        var r: MediaMetadataRetriever? = null
        return try {
            r = MediaMetadataRetriever()
            r.setDataSource(file.absolutePath)
            val bmp = r.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) {
                // v0.1.260 (audit L-V3): recycle the unusable frame.
                bmp.recycle()
                return null
            }
            var sample = 1
            while (w / sample > 170 || h / sample > 128) sample *= 2
            if (sample == 1) bmp else {
                // v0.1.260 (audit L-V3): the scaled copy replaces the
                // full-size frame — recycle the original (one per
                // thumbnail, up to 20 per queue).
                val scaled = Bitmap.createScaledBitmap(bmp, w / sample, h / sample, true)
                bmp.recycle()
                scaled
            }
        } catch (_: Throwable) { null }
        finally { try { r?.release() } catch (_: Throwable) { } }
    }

    private fun multiStartThumbThread() {
        if (multiThumbAlive) return
        multiThumbAlive = true
        multiThumbThread = Thread {
            try {
                while (true) {
                    // v0.1.232: NO more "sleep while the worker is
                    // alive" — thumbnails must load DURING a
                    // compress, not after. The retriever path
                    // below needs no engine lock, so it runs in
                    // parallel with the encode. Only the FFmpeg
                    // fallback path waits for the lock.
                    val item = synchronized(multiItems) {
                        multiItems.firstOrNull { !it.removed && it.thumb == null && !it.thumbFailed }
                    } ?: break
                    try {
                        val atMs = if (item.durationMs > 0) item.durationMs / 4 else 1000L
                        // v0.1.232: try the built-in retriever
                        // first (no lock, works during an encode).
                        var bmp = multiThumbViaRetriever(item.file, atMs)
                        if (bmp == null) {
                            // Fallback: FFmpeg extractFrame, for
                            // formats the retriever cannot read.
                            // tryLock: if an encode holds the lock,
                            // wait a bit and retry this video later
                            // (do not spin, do not mark it failed).
                            val jpg = File(cacheDir, "multi_thumb_${System.currentTimeMillis()}.jpg")
                            val latch = CountDownLatch(1)
                            if (!multiEngineLock.tryLock(2, TimeUnit.SECONDS)) {
                                Thread.sleep(1000)
                                continue
                            }
                            try {
                                VideoToolsEngine.extractFrame(item.file.absolutePath, jpg.absolutePath, atMs) { _, _ -> latch.countDown() }
                                latch.await(20, TimeUnit.SECONDS)
                            } finally {
                                multiEngineLock.unlock()
                            }
                            bmp = multiDecodeThumb(jpg)
                            try { jpg.delete() } catch (_: Throwable) { }
                        }
                        if (bmp != null) {
                            item.thumb = bmp
                            runOnUiThread {
                                val rv = item.rowViews
                                if (rv != null) {
                                    rv.thumbView.setImageBitmap(bmp)
                                    rv.thumbView.visibility = View.VISIBLE
                                    rv.playBadge.visibility = View.GONE
                                }
                            }
                        } else {
                            // v0.1.225 (Multi audit, HIGH): this video
                            // cannot make a thumbnail — mark it failed
                            // so the thread moves on to the next video
                            // instead of retrying this one forever and
                            // stalling every later thumbnail.
                            item.thumbFailed = true
                        }
                    } catch (_: Throwable) {
                        // v0.1.225: same as above — a failing video
                        // must not block the rest of the queue.
                        item.thumbFailed = true
                    }
                }
            } catch (_: Throwable) {
            } finally {
                multiThumbAlive = false
            }
        }.apply { start() }
    }

    /** Decode a thumbnail jpg downsampled to ~170px wide, so 20
     *  thumbnails never hold 20 full-size bitmaps in memory. */
    private fun multiDecodeThumb(jpg: File): Bitmap? {
        return try {
            if (!jpg.exists() || jpg.length() <= 0) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(jpg.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (w / sample > 170 || h / sample > 128) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(jpg.absolutePath, opts)
        } catch (_: Throwable) { null }
    }

    // ---- Shared row pieces ----

    /** A row card: white, light border, 12dp radius, 10dp padding. */
    private fun multiRowCard(): Pair<LinearLayout, GradientDrawable> {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(AppTheme.bg(Color.WHITE))
            setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        return row to bg
    }

    /** Thumbnail box (64x64dp PERFECT SQUARE, v0.1.218) with a
     *  play badge. Tap = Play (full-screen player). The bitmap
     *  fills it when ready. (user 2026-12-01 16:09 IST, screenshot
     *  37441_4_7943.jpg: "Left side box perfect square perfect
     *  size la irntha better.. Professional a venum." Was 64x48,
     *  a rectangle — now a perfect square, same width.) */
    private fun multiThumbBox(item: MultiItem, onPlay: () -> Unit): Triple<FrameLayout, ImageView, TextView> {
        val box = FrameLayout(this).apply {
            setBackgroundColor(AppTheme.bg(Color.parseColor("#37474F")))
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            isClickable = true
            isFocusable = true
            setOnClickListener { onPlay() }
        }
        // Rounded corners on the thumb box.
        box.clipToOutline = true
        box.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.INVISIBLE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val badge = TextView(this).apply {
            text = "▶"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        box.addView(img)
        box.addView(badge)
        if (item.thumb != null) {
            img.setImageBitmap(item.thumb)
            img.visibility = View.VISIBLE
            badge.visibility = View.GONE
        }
        return Triple(box, img, badge)
    }

    private fun multiMetaLine(item: MultiItem): String {
        val res = if (item.width > 0 && item.height > 0) "${item.width}×${item.height}" else ""
        val parts = listOf(
            FileUtils.formatSize(item.size),
            if (item.durationMs > 0) formatClock(item.durationMs) else "",
            res
        ).filter { it.isNotEmpty() }
        return parts.joinToString(" • ")
    }

    /** Small text button (X, drag handle, menu). */
    private fun multiIconButton(text: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(dp(6), dp(4), dp(6), dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    // ---- List screen ----

    private fun showMultiListScreen() {
        val content = newFixedToolOverlay("Multi Compress")
        multiRoot = null
        val countText = TextView(this).apply {
            text = multiCountText()
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        content.addView(countText)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(4) }
        }
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(listBox)
        content.addView(scroll)
        // Add-more row (dashed border, + icon).
        val addMore = TextView(this).apply {
            text = "+  Add more videos"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(Color.parseColor("#F8BBD0")), dp(6).toFloat(), dp(4).toFloat())
            }
            setPadding(dp(12), dp(14), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (multiItems.count { !it.removed } >= multiMaxBatch) {
                    toast("Batch is full — max $multiMaxBatch videos")
                } else {
                    pickMultiThen { showMultiListScreen() }
                }
            }
        }
        content.addView(addMore)
        // Bottom bar — FIXED (user 2026-12-01 14:03 IST): the list
        // scrolls, the buttons never move, always visible.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        bar.addView(popupPillButton("Back", false) {
            dismissToolOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        })
        bar.addView(popupPillButton("Next", true) {
            if (multiItems.none { !it.removed }) {
                toast("Pick at least one video first")
            } else {
                showMultiOptionsScreen()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(6) }
        })
        content.addView(bar)
        multiListBox = listBox
        multiCountView = countText
        multiRebuildList()
    }

    private var multiListBox: LinearLayout? = null
    private var multiCountView: TextView? = null

    private fun multiRebuildList() {
        val box = multiListBox ?: return
        box.removeAllViews()
        multiCountView?.text = multiCountText()
        val items = multiSnapshot().filter { !it.removed }
        for (item in items) {
            item.rowViews = null
            box.addView(multiListRow(item))
        }
        if (items.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "No videos yet — tap “Add more videos” to pick some."
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text_secondary))
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(24), dp(12), dp(24))
            })
        }
    }

    /** One List-screen row: thumbnail (tap = Play) + name / meta /
     *  quality chip + drag handle (long-press to reorder) + X. */
    private fun multiListRow(item: MultiItem): LinearLayout {
        val (row, cardBg) = multiRowCard()
        val (thumbBox, thumbImg, playBadge) = multiThumbBox(item) {
            try { showFullScreenPlayer(item.sourceUri) } catch (_: Throwable) { }
        }
        row.addView(thumbBox)
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        val nameText = TextView(this).apply {
            text = item.name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val metaText = TextView(this).apply {
            text = multiMetaLine(item)
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val qualityChip = TextView(this).apply {
            text = multiEffectiveQuality(item)
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(1), AppTheme.border(pinkBorder))
            }
            setPadding(dp(8), dp(3), dp(8), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        middle.addView(nameText)
        middle.addView(metaText)
        middle.addView(qualityChip)
        row.addView(middle)
        // Right column: remove X (TOP) + drag handle (BOTTOM).
        // v0.1.218 (user 2026-12-01 16:09 IST, screenshot
        // 37441_4_7943.jpg): "Drag Click panu pothu X mistouch
        // aaga possible irku la.. So mela X uhh then Keela Drag
        // button perfect size la professional aa." The old order
        // (Drag top + X bottom, small + touching) caused
        // mistouches when the user grabbed Drag. Now X is on top,
        // Drag is below, each a 40×40dp touch target with an 8dp
        // gap between them — clearly separated, big enough to tap
        // without hitting the other.
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val remove = multiIconButton("✕") {
            item.removed = true
            // v0.1.270 (C5): the item's input is no longer a live
            // job's file — drop its in-use registration.
            try { CacheManager.unmarkInUse(item.file) } catch (_: Throwable) { }
            recycleMultiThumb(item)
            synchronized(multiItems) { multiItems.remove(item) }
            multiRebuildList()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        val handle = TextView(this).apply {
            text = "⋮⋮"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(8) }
            isClickable = true
            isFocusable = true
        }
        handle.setOnLongClickListener {
            val from = multiItems.indexOf(item)
            if (from < 0) return@setOnLongClickListener false
            val data = ClipData.newPlainText("multi_index", from.toString())
            val shadow = View.DragShadowBuilder(row)
            row.startDragAndDrop(data, shadow, row, 0)
            true
        }
        right.addView(remove)
        right.addView(handle)
        row.addView(right)
        // Drag-and-drop reorder: dropping a row onto another row
        // moves the dragged video to that position.
        row.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    if (event.localState === row) row.alpha = 0.5f
                    true
                }
                DragEvent.ACTION_DRAG_ENTERED -> {
                    cardBg.setColor(AppTheme.bg(pinkCard))
                    true
                }
                DragEvent.ACTION_DRAG_EXITED -> {
                    cardBg.setColor(AppTheme.bg(Color.WHITE))
                    true
                }
                DragEvent.ACTION_DROP -> {
                    cardBg.setColor(AppTheme.bg(Color.WHITE))
                    val from = event.clipData?.getItemAt(0)?.text?.toString()?.toIntOrNull()
                    val to = multiItems.indexOf(item)
                    if (from != null && from in multiItems.indices && to in multiItems.indices && from != to) {
                        val moved = multiItems.removeAt(from)
                        multiItems.add(to, moved)
                        multiRebuildList()
                    }
                    true
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    row.alpha = 1f
                    cardBg.setColor(AppTheme.bg(Color.WHITE))
                    true
                }
                else -> false
            }
        }
        item.rowViews = MultiRowViews(
            row, thumbImg, playBadge, nameText, metaText, qualityChip,
            FrameLayout(this), View(this), TextView(this),
            GradientDrawable(), GradientDrawable(), remove
        )
        return row
    }

    // ---- Options screen ----

    private val multiResolutions = listOf("Original", "1080p", "720p", "480p")

    /** Slow-preset warning (v0.1.226, user 2026-12-02 11:05 IST,
     *  narrowed 11:10 IST): tapping "Ultra Slow" ONLY shows a
     *  Warning popup with clear bullet points + an OK button.
     *  Balance does NOT show it (user: "Ila balance ku vendama,
     *  Ultra Slow ku matu Popup"). It does NOT change the
     *  selection — the chip stays selected; OK just dismisses
     *  the popup. */
    /** Slow-preset warning (v0.1.226, user 2026-12-02 11:05 IST,
     *  narrowed 11:10 IST, professional redesign 11:11 IST, extra
     *  time made clear 11:12 IST): tapping "Ultra Slow" ONLY shows
     *  a Warning popup. Header is CENTERED at the top (amber "!"
     *  symbol + "Warning"), the preset is a centered pink pill, a
     *  thin divider separates the header from the bullets, bullets
     *  have a proper hanging indent, and the "extra time" bullet is
     *  BOLD + deep amber so it stands out clearly. An OK button
     *  dismisses it. Balance does NOT show it. It does NOT change
     *  the selection — the chip stays selected. */
    /** Slow-preset warning (v0.1.226, user 2026-12-02 11:05 IST,
     *  narrowed 11:10 IST, FULL REDESIGN 11:14 IST, worth-it made
     *  clear 11:15 IST): tapping "Ultra Slow" ONLY shows a
     *  Warning popup. Fully redesigned: a hero icon (soft amber
     *  halo + amber "!" circle) centered at the top, "Warning"
     *  title centered below it, the preset as a centered pink
     *  pill, then the extra-time message in a highlighted
     *  soft-amber callout box (bold deep amber), then the
     *  worth-it point in a soft-pink callout box (bold pink —
     *  best compression, smallest file size), then the remaining
     *  bullet, then OK. Balance does NOT show it. It does NOT
     *  change the selection — the chip stays selected. */
    private fun showMultiSpeedWarning(presetName: String) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(20), dp(20), dp(20), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // Hero icon, CENTERED: soft amber halo + amber "!" circle.
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val halo = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(Color.parseColor("#FFF3E0")))
            }
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        val icon = TextView(this).apply {
            text = "!"
            textSize = 26f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(Color.parseColor("#FFA000")))
            }
            layoutParams = FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER)
        }
        halo.addView(icon)
        heroRow.addView(halo)
        card.addView(heroRow)
        // Title, CENTERED.
        card.addView(TextView(this).apply {
            text = "Warning"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        // Preset pill, CENTERED: pink outline, pink text.
        val pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        pillRow.addView(TextView(this).apply {
            text = presetName
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(15).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(pinkDark))
            }
            setPadding(dp(14), dp(5), dp(14), dp(5))
        })
        card.addView(pillRow)
        // Extra-time callout: soft amber box, bold deep-amber text.
        val callout = TextView(this).apply {
            text = "Takes extra time — much slower than Fast & Ultra Fast"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(Color.parseColor("#E65100")))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.parseColor("#FFF3E0")))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        card.addView(callout)
        // Worth-it callout: soft pink box, bold pink text — the
        // "it's worth it" point made clear (v0.1.226, user
        // 11:15–11:16 IST): you'll get the BEST result.
        val worthCallout = TextView(this).apply {
            text = "But it's worth it — you'll get the best result"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.parseColor("#FCE4EC")))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        card.addView(worthCallout)
        // Remaining bullets (hanging indent: dot column + text
        // column, so a wrapped line aligns under the text).
        val bullets = listOf(
            "Best compression — smallest file size",
            "Don't worry — start it and do other work, it keeps running in the background"
        )
        for (b in bullets) {
            val brow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            brow.addView(TextView(this).apply {
                text = "•"
                textSize = 14f
                setTextColor(AppTheme.text(pinkDark))
                layoutParams = LinearLayout.LayoutParams(dp(22), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            brow.addView(TextView(this).apply {
                text = b
                textSize = 14f
                setTextColor(getColor(R.color.femilaa_text))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            })
            card.addView(brow)
        }
        val okBtn = popupPillButton("OK", true) { dialog.dismiss() }
        okBtn.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }
        okBtn.setPadding(0, dp(12), 0, dp(12))
        card.addView(okBtn)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.show()
    }

    /** Back warning (v0.1.227, user 2026-12-02 11:25 IST, revised
     *  11:31 IST, professional redesign 11:32 IST): when the
     *  queue is RUNNING and the user taps Back, show a
     *  PROFESSIONAL warning (same style as the Ultra Slow
     *  warning): hero icon (soft amber halo + amber "!" circle),
     *  "Are you sure?" title, an amber callout (going back stops
     *  the running compression), and — only when completed
     *  (DONE) videos are NOT saved yet — a pink callout
     *  reminding the user to save them before leaving. Then two
     *  buttons side by side: "Leave" (goes to the Options
     *  screen; the queue stops, videos go back to Waiting) on
     *  the LEFT, "Stay" (keeps compressing) on the RIGHT (user
     *  11:33 IST). Only shown while the worker is alive; when
     *  nothing is running, Back proceeds directly
     *  (multiBackStart). */
    private fun showMultiBackWarning() {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(20), dp(20), dp(20), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        // Hero icon, CENTERED: soft amber halo + amber "!" circle.
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val halo = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(Color.parseColor("#FFF3E0")))
            }
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        val icon = TextView(this).apply {
            text = "!"
            textSize = 26f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(AppTheme.text(Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(Color.parseColor("#FFA000")))
            }
            layoutParams = FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER)
        }
        halo.addView(icon)
        heroRow.addView(halo)
        card.addView(heroRow)
        // Title, CENTERED.
        card.addView(TextView(this).apply {
            text = "Are you sure?"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        // Amber callout: going back stops the running compression.
        val stopCallout = TextView(this).apply {
            text = "Going back will stop the running compression."
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(Color.parseColor("#E65100")))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.parseColor("#FFF3E0")))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        card.addView(stopCallout)
        // Pink callout, ONLY when completed videos are not saved
        // yet: remind the user to save them before leaving.
        val hasUnsavedDone = multiItems.any { !it.removed && it.status == MultiStatus.DONE && !it.saved }
        if (hasUnsavedDone) {
            val saveCallout = TextView(this).apply {
                text = "Completed videos not saved yet — save them before leaving."
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(AppTheme.text(pinkDark))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(AppTheme.bg(Color.parseColor("#FCE4EC")))
                }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            card.addView(saveCallout)
        }
        // Two buttons side by side: Leave (goes back, queue
        // stops) on the LEFT, Stay (keeps compressing) on the
        // RIGHT (user 2026-12-02 11:33 IST: "Stay button right
        // la varanum").
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        btnRow.addView(popupPillButton("Leave", false) {
            dialog.dismiss()
            multiBackStart()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        })
        btnRow.addView(popupPillButton("Stay", true) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(6) }
        })
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.show()
    }

    private fun showMultiOptionsScreen() {
        val content = newFixedToolOverlay("Options")
        multiRoot = null
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(box)
        content.addView(scroll)
        // v0.1.218 (user 2026-12-01 16:04 IST, screenshot
        // 37439_2_5zrc.jpg): Options screen redesigned
        // professionally in the Quick style — Quality is 4 CRF
        // boxes + a Smart box (optionRow, same as Quick), Codec
        // removed from this screen. Smart sets multiQuality =
        // "Smart": the worker picks ONE CRF per video from its
        // bitrate (multiSmartCrf, v0.1.219) and runs one encode
        // (v0.1.224, no ladder) — no 3-encode Smart.
        // v0.1.223: QUALITY label topMargin 8dp (not 16dp) — the
        // screen must fit with NO scroll on ~800dp phones.
        box.addView(sectionLabel("QUALITY").apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })
        // V-M4 (option C): no CRF numbers on the Options labels —
        // the worker can escalate past the picked CRF, so the number
        // was a promise the result could not keep. The REAL CRF is
        // shown per row after encoding instead.
        val multiQualityBoxes = listOf(
            Triple("High", "Estimated 20–40% smaller", "High"),
            Triple("Balanced", "Estimated 40–60% smaller", "Balanced"),
            Triple("Low", "Estimated 60–75% smaller", "Low"),
            Triple("Lowest", "Estimated 75–90% smaller", "Lowest"),
            Triple("Smart", "Auto CRF  •  best size per video", "Smart")
        )
        val multiQualityRows = mutableListOf<LinearLayout>()
        for ((name, detail, value) in multiQualityBoxes) {
            val row = optionRow(name, detail, multiQuality == value) {
                multiQuality = value
                for ((i, r) in multiQualityRows.withIndex()) setOptionRowSelected(r, multiQualityBoxes[i].third == multiQuality)
            }
            multiQualityRows.add(row)
            box.addView(row)
        }
        // v0.1.223 (user 2026-12-01 20:42 IST, phone test): Options
        // screen STILL scrolled — the 24dp section gaps (v0.1.222
        // space management) made the content too tall. Gaps back to
        // 16dp, bottom bar topMargin 8dp, QUALITY label topMargin
        // 8dp, SPEED grid topMargin 4dp, Per Video row padding
        // 10dp vertical — ~56dp saved in total, so the screen fits
        // with NO scroll even on ~800dp phones. ONLY the Options
        // screen changed.
        box.addView(sectionLabel("RESOLUTION"))
        box.addView(chipRow(multiResolutions, multiResolutions.indexOf(multiResLabel(multiRes))) { idx ->
            multiRes = when (multiResolutions[idx]) {
                "1080p" -> VideoCompressor.Resolution.P1080
                "720p" -> VideoCompressor.Resolution.P720
                "480p" -> VideoCompressor.Resolution.P480
                else -> VideoCompressor.Resolution.ORIGINAL
            }
        })
        // v0.1.220 (user 2026-12-01 17:27 IST): "ila ta option
        // screen la preset speed um veikalam" — SPEED option on the
        // Options screen (global, like Quality/Resolution). Fast is
        // the default (Multi was 5 min for a 59-sec video on
        // "medium"); Best Quality keeps the old "medium" behaviour.
        // v0.1.222 (user 2026-12-01 19:58 IST): SPEED redesigned —
        // 2 rows x 4 buttons, professional: Ultra Fast, Fast,
        // Balance, Ultra Slow. (Only SPEED changed here — Quality,
        // Resolution, info text and Per Video are untouched, per
        // user 2026-12-01 19:59 IST: "Speed a matu Matha sonnen".)
        // Each chip takes half the row (weight 1) so the grid is
        // even on all screen widths (global fit).
        // v0.1.222 (user 2026-12-01 20:07 IST): "Slow = Best
        // Result" hint right next to the SPEED heading (same line,
        // left side) — professional, not below the chips and not
        // right-aligned.
        val speedHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        speedHead.addView(TextView(this).apply {
            text = "SPEED"
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
        })
        speedHead.addView(TextView(this).apply {
            text = "•  Slow = Best Result"
            textSize = 11f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        })
        box.addView(speedHead)
        val multiPresetNames = listOf("Ultra Fast", "Fast", "Balance", "Ultra Slow")
        val multiPresetChips = mutableListOf<TextView>()
        val speedGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        for (rowStart in multiPresetNames.indices step 2) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (rowStart > 0) topMargin = dp(8) }
            }
            for (i in rowStart until minOf(rowStart + 2, multiPresetNames.size)) {
                val c = chip(multiPresetNames[i], multiPreset == multiPresetNames[i]) {
                    multiPreset = multiPresetNames[i]
                    for ((j, cc) in multiPresetChips.withIndex()) setChipSelected(cc, multiPresetNames[j] == multiPreset)
                    // v0.1.226 (user 2026-12-02 11:10 IST): Ultra
                    // Slow ONLY shows a Warning popup (bullet points
                    // + OK). Balance does NOT (user: "Ila balance ku
                    // vendama, Ultra Slow ku matu Popup"). The
                    // selection stays; OK just dismisses the popup.
                    if (multiPreset == "Ultra Slow") {
                        showMultiSpeedWarning(multiPreset)
                    }
                }
                c.layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { if (i % 2 == 1) marginStart = dp(8) }
                multiPresetChips.add(c)
                row.addView(c)
            }
            speedGrid.addView(row)
        }
        box.addView(speedGrid)
        // Codec REMOVED from this screen (user 2026-12-01 16:04
        // IST: "Codec vendam inga"). Global codec stays H.264
        // (default). Codec is also removed from the Per Video
        // popup (user 2026-12-01 16:08 IST), so every Multi video
        // uses H.264 unless the code sets it otherwise.
        box.addView(TextView(this).apply {
            // v0.1.234 (user 2026-12-02 13:26 IST): "Antha
            // instructions um lite aa Buttom move" — move the
            // info text a little bit DOWN too. topMargin 16 → 24
            // (8dp down). ONLY this text — nothing else touched.
            text = "These settings apply to all videos. To give one video its own settings, use Per Video below."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(24) }
        })
        // Per Video row — opens the per-video list (preview rows
        // with a Menu Button per video).
        // v0.1.234 (user 2026-12-02 13:29 IST): "Noo, Epayu Pola
        // Buttom mela Instructions same place la.. 2um sethu lite
        // aa bottom move" — NO separate extra gap. The Instructions
        // stay in their usual place just above the Per Video
        // button, and BOTH move down TOGETHER a little bit (8dp).
        // So this row keeps topMargin 16 (gap unchanged); it moves
        // down 8dp automatically because the info text above it
        // moved down 8dp. The earlier 32dp (16dp extra gap) is
        // REVERTED.
        val perVideoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(pinkBorder))
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            isClickable = true
            isFocusable = true
            setOnClickListener { showMultiPerVideoScreen() }
        }
        perVideoRow.addView(TextView(this).apply {
            text = "Per Video — set each video's own options"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        perVideoRow.addView(TextView(this).apply {
            text = "›"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
        })
        box.addView(perVideoRow)
        // Bottom bar — FIXED: Back + Apply To All.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        bar.addView(popupPillButton("Back", false) {
            showMultiListScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        })
        bar.addView(popupPillButton("Apply To All", true) {
            showMultiCompressScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 2f).apply { marginStart = dp(6) }
        })
        content.addView(bar)
    }

    // ---- Per Video screen (list with preview + Menu Button) ----

    private fun showMultiPerVideoScreen() {
        val content = newFixedToolOverlay("Per Video")
        multiRoot = null
        content.addView(TextView(this).apply {
            text = "Tap the menu button on a video to set its own Quality, Resolution and Codec. Videos with no override use the global settings."
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(listBox)
        content.addView(scroll)
        for (item in multiSnapshot().filter { !it.removed }) {
            item.rowViews = null
            listBox.addView(multiPerVideoRow(item))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        bar.addView(popupPillButton("Back", false) {
            showMultiOptionsScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        })
        bar.addView(popupPillButton("Compress All", true) {
            showMultiCompressScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 2f).apply { marginStart = dp(6) }
        })
        content.addView(bar)
    }

    /** One Per Video row: thumbnail (tap = Play) + name / meta /
     *  effective settings + Menu Button (⋮) -> per-video popup. */
    private fun multiPerVideoRow(item: MultiItem): LinearLayout {
        val (row, _) = multiRowCard()
        val (thumbBox, thumbImg, playBadge) = multiThumbBox(item) {
            try { showFullScreenPlayer(item.sourceUri) } catch (_: Throwable) { }
        }
        row.addView(thumbBox)
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        val nameText = TextView(this).apply {
            text = item.name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val metaText = TextView(this).apply {
            text = multiMetaLine(item)
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val settingsText = TextView(this).apply {
            text = multiSettingsSummary(item)
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        middle.addView(nameText)
        middle.addView(metaText)
        middle.addView(settingsText)
        row.addView(middle)
        val menuBtn = multiIconButton("⋮") {
            showMultiPerVideoPopup(item) { showMultiPerVideoScreen() }
        }.apply { textSize = 22f }
        row.addView(menuBtn)
        item.rowViews = MultiRowViews(
            row, thumbImg, playBadge, nameText, metaText, settingsText,
            FrameLayout(this), View(this), TextView(this),
            GradientDrawable(), GradientDrawable(), menuBtn
        )
        return row
    }

    /** Per-video settings popup: Quality + Resolution + Codec for
     *  THAT video only. Each group starts with "Global" (clear
     *  the override, use the global setting). Resolution MUST
     *  include "Original" — the best option, keep the video's own
     *  resolution (user 2026-12-01 12:41 IST). */
    private fun showMultiPerVideoPopup(item: MultiItem, onDone: () -> Unit) {
        val dialog = AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), com.hakunaa.app.core.AppTheme.liteBorder())
            }
            setPadding(dp(20), dp(20), dp(20), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = item.name
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        // v0.1.222: meta line under the name (duration • size • dimensions).
        card.addView(TextView(this).apply {
            text = multiMetaLine(item)
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        // v0.1.222 (user 2026-12-01 20:08 IST): divider under the
        // name/meta — separates the header from the options.
        card.addView(View(this).apply {
            setBackgroundColor(AppTheme.border(0xFFE0E0E0.toInt()))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { topMargin = dp(16) }
        })
        // Working copies — applied only on Done.
        var selQuality: String? = item.quality
        var selRes: VideoCompressor.Resolution? = item.resolution
        // v0.1.222 (user 2026-12-01 20:00 IST): Per Video popup
        // fully redesigned — simple + professional. Quality and
        // Resolution are CHIPS now (not boxes), so the whole popup
        // fits with NO scroll (the old 11 boxes needed a ScrollView
        // capped at 55% height). The detail line shows the selected
        // quality only. Codec stays removed. Cancel + Done are
        // unchanged (fixed at the bottom).
        // Quality chips (Global = follow the Options screen).
        val qualityOpts = listOf(
            Triple("Global", "Use global setting", null as String?),
            Triple("High", "Estimated 20–40% smaller", "High"),
            Triple("Balanced", "Estimated 40–60% smaller", "Balanced"),
            Triple("Low", "Estimated 60–75% smaller", "Low"),
            Triple("Lowest", "Estimated 75–90% smaller", "Lowest"),
            Triple("Smart", "Auto CRF  •  best size per video", "Smart")
        )
        card.addView(sectionLabel("Quality"))
        val qualityDetail = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            // v0.1.222: detail in a soft pink box — the selected
            // quality's effect, highlighted professionally.
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(AppTheme.bg(pinkCard))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val qualityChips = mutableListOf<TextView>()
        fun refreshQualityDetail() {
            val idx = qualityOpts.indexOfFirst { it.third == selQuality }
            val (qName, qDetail, _) = if (idx >= 0) qualityOpts[idx] else qualityOpts[0]
            qualityDetail.text = "$qName  •  $qDetail"
        }
        for (rowStart in qualityOpts.indices step 3) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            for (i in rowStart until minOf(rowStart + 3, qualityOpts.size)) {
                val (qName, _, qValue) = qualityOpts[i]
                val c = chip(qName, selQuality == qValue) {
                    selQuality = qValue
                    for ((j, cc) in qualityChips.withIndex()) setChipSelected(cc, qualityOpts[j].third == selQuality)
                    refreshQualityDetail()
                }
                // v0.1.222: equal-width chips (weight 1) — every row
                // aligns, like the SPEED grid.
                c.layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { if (i != rowStart) marginStart = dp(8) }
                qualityChips.add(c)
                row.addView(c)
            }
            card.addView(row)
        }
        card.addView(qualityDetail)
        refreshQualityDetail()
        // Resolution chips (Global = follow the Options screen).
        val resOpts = listOf(
            Triple("Global", "Use global setting", null as VideoCompressor.Resolution?),
            Triple("Original", "No downscale", VideoCompressor.Resolution.ORIGINAL),
            Triple("1080p", "Full HD", VideoCompressor.Resolution.P1080),
            Triple("720p", "HD", VideoCompressor.Resolution.P720),
            Triple("480p", "Smaller file", VideoCompressor.Resolution.P480)
        )
        card.addView(sectionLabel("Resolution"))
        val resChips = mutableListOf<TextView>()
        for (rowStart in resOpts.indices step 3) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            for (i in rowStart until minOf(rowStart + 3, resOpts.size)) {
                val (rName, _, rValue) = resOpts[i]
                val c = chip(rName, selRes == rValue) {
                    selRes = rValue
                    for ((j, cc) in resChips.withIndex()) setChipSelected(cc, resOpts[j].third == selRes)
                }
                // v0.1.222: equal-width chips (weight 1) — every row
                // aligns, like the SPEED grid.
                c.layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { if (i != rowStart) marginStart = dp(8) }
                resChips.add(c)
                row.addView(c)
            }
            card.addView(row)
        }
        // Codec REMOVED from this popup (user 2026-12-01 16:08
        // IST: "Codec vendam"). This video uses the global codec
        // (H.264 default); item.codec is no longer set here.
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        btnRow.addView(popupPillButton("Cancel", false) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(6) }
        })
        btnRow.addView(popupPillButton("Done", true) {
            item.quality = selQuality
            item.resolution = selRes
            dialog.dismiss()
            onDone()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(6) }
        })
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }


    // ---- Compress + Results (ONE live list, v0.1.217) ----
    // NOT a normal Result screen: one live list that is BOTH the
    // compressing screen AND the results screen. Each row's SIDE
    // BUTTON is the status — progress FILLS inside the button
    // (light pink, 0% -> 100%), then it becomes "Save".

    private var multiCompressListBox: LinearLayout? = null
    private var multiOverallBar: com.google.android.material.progressindicator.LinearProgressIndicator? = null
    private var multiOverallText: TextView? = null
    private var multiSummaryText: TextView? = null
    private var multiBackBtn: TextView? = null
    private var multiSaveAllBtn: TextView? = null
    // v0.1.228: notification permission launcher (Android 13+).
    // v0.1.252 (user 2026-12-03 16:46 IST): "Notification sila time
    // varala" — the permission dialog is ASYNC: showSingleCompress-
    // Notification() calls notify() BEFORE the user grants, so the
    // first compress drops the notification silently, and the old
    // empty launcher callback never re-posted it. Now the callback
    // re-posts when granted (and re-asserts the Multi service
    // notification), so the notification reliably appears.
    private var singleNotifActive = false
    private var singleNotifText = "Compressing video…"
    // v0.1.269: true only when the plain-notification fallback
    // is the one showing (service start failed) — hide() then
    // cancels it; false when the service owns the notification.
    private var singleNotifFallback = false
    // v0.1.270 (C1): run generation — bumped in
    // dismissToolOverlay(). A non-modal encode (Audio / Cut /
    // Crop / Thumbnail) that finishes AFTER the user left must
    // not show its result screen or save anything: its onDone
    // checks the generation it captured at start and returns
    // early when it changed. The cancel in dismissToolOverlay
    // stops the encode itself; the token closes the race where
    // the encode finished just as the user left (its onDone was
    // already queued on the UI thread).
    private var singleRunGeneration = 0
    // (v0.1.277 L-4): failure status lines for Convert / Rotate
    // (the only single tools without a ProgressViews status line).
    private var convertStatusView: TextView? = null
    private var rotateStatusView: TextView? = null
    // V-H2 (2026-12-06 audit): one in-flight flag for every modal
    // single-tool run (Quick / Advanced / Convert / Rotate / Audio /
    // Cut / Crop / Capture / Attach) — a double-tap used to start
    // two concurrent encodes. Set at the top of each run*, cleared
    // in its onDone (every path) and in dismissToolOverlay, so a
    // discarded run can never block the next one. Smart keeps its
    // own smartRunning flag.
    private var singleRunActive = false

    // v0.1.350: notification Cancel + foreground-service
    // timeout for the active single run. The handler receives
    // timeout=true for the Android time-limit stop, false for a
    // user Cancel tap. Quick / Smart / Advanced register their
    // own (dialog + temp cleanup); other single tools use the
    // generic handler below. Exactly one Cancel action exists
    // in the notification.
    private var singleCancelHandler: ((Boolean) -> Unit)? = null
    private var activeCompressDialog: Dialog? = null
    private var multiWorkerGeneration = 0

    /** Generic single-run cancel/timeout: stop both engines,
     *  dismiss the progress popup, clear the notification,
     *  restore the run guards. The generation bump makes the
     *  cancelled run's late onDone a no-op. */
    private fun cancelSingleRun(timeout: Boolean) {
        if (!singleRunActive && !smartRunning) return
        singleRunGeneration++
        try { VideoCompressor.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
        try { VideoToolsEngine.cancel(VideoCompressor.OWNER_SINGLE) } catch (_: Throwable) { }
        try { activeCompressDialog?.dismiss() } catch (_: Throwable) { }
        activeCompressDialog = null
        hideSingleCompressNotification()
        singleRunActive = false
        smartRunning = false
        toast(
            if (timeout) {
                "Processing stopped — Android time limit reached. Please try again."
            } else {
                "Cancelled"
            }
        )
    }

    /** Multi queue cancel/timeout from the notification: the
     *  current video becomes Cancelled, waiting videos stay
     *  Waiting (Start resumes them), partial output is deleted
     *  by the worker, notification cleared at once. */
    private fun cancelMultiRun(timeout: Boolean) {
        if (!multiWorkerAlive) return
        multiCancelled = true
        try { VideoCompressor.cancel(VideoCompressor.OWNER_MULTI) } catch (_: Throwable) { }
        try { VideoToolsEngine.cancel(VideoCompressor.OWNER_MULTI) } catch (_: Throwable) { }
        try { MultiCompressService.stop(this) } catch (_: Throwable) { }
        multiNotifActive = false
        toast(
            if (timeout) {
                "Processing stopped — Android time limit reached. Please try again."
            } else {
                "Multi compress cancelled"
            }
        )
        runOnUiThread { multiRefreshBottomBar() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Notification Cancel actions land here (singleTop).
        when {
            intent.action == SingleCompressService.ACTION_CANCEL ||
                intent.getStringExtra("femilaa_cancel") == "single" -> {
                val handler = singleCancelHandler
                if (handler != null) handler(false) else cancelSingleRun(false)
            }
            intent.action == MultiCompressService.ACTION_CANCEL ||
                intent.getStringExtra("femilaa_cancel") == "multi" -> {
                cancelMultiRun(false)
            }
        }
    }
    // V-H2: a Save tap (any result screen) runs only once at a
    // time — a double-tap used to write two MediaStore copies.
    private var saveInFlight = false
    // V-H2 (Multi): Save All runs only once at a time.
    private var multiSaveAllRunning = false
    // Notification nit (2026-12-06 audit): true while a system
    // picker / permission dialog is up — onPause clears
    // activityVisible then, so a done notification must not fire
    // for an encode finishing mid-picker-flow.
    private var pickerFlowActive = false
    // W-M5 (Multi): true while the Multi queue is running; true
    // while the plain-notification fallback is the one showing
    // for Multi (service start failed) — see singleNotifFallback
    // for the Single path.
    private var multiNotifActive = false
    private var multiNotifFallback = false
    private var multiNotifText = "Compressing videos…"
    // v0.1.267: "done" notification id (plain notification, posted
    // only when an encode finishes while the app is backgrounded).
    private val doneNotifId = 4103
    private val multiNotifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            pickerFlowActive = false
            if (granted) {
                if (singleNotifActive) showSingleCompressNotification(singleNotifText)
                if (multiWorkerAlive) {
                    try {
                        MultiCompressService.start(this)
                    } catch (_: Throwable) {
                        // Only fall back while the queue is still
                        // running — otherwise a stale "Compressing"
                        // notification would outlive the queue.
                        if (multiNotifActive) {
                            multiNotifFallback = true
                            postPlainMultiNotification()
                        }
                    }
                }
            }
        }

    private fun showMultiCompressScreen() {
        // v0.1.233 (user 2026-12-02 13:16 IST, screenshot):
        // "Top Heading um X um lite aa mela move panitu" — move
        // the heading + X a little bit up. topExtraDp 16 → 8
        // (8dp up). ONLY this screen — the shared overlay
        // function is untouched, List/Options/other screens keep
        // their spacing ("Matha thu lam don't touch").
        val content = newFixedToolOverlay("Multi Compress", 8)
        multiRoot = toolOverlay
        multiCancelled = false
        // Overall progress in a BOX (v0.1.219, user 2026-12-01
        // 16:51 IST, screenshot 37445_7_vk2x.jpg): "And also top
        // Progress bar professional a Box potu adhu inside varra
        // mari excellent aa." The thin bar sat bare on the white
        // background. Now the bar + its "N of M done • %" text live
        // together inside one professional card — same style as the
        // summary card below (pinkCard bg, pinkBorder stroke, 12dp
        // rounded corners, 14/12dp padding), so the progress reads
        // as one clean unit instead of a floating line.
        // (The pill fix from v0.1.218 still applies: trackCorner-
        // Radius = half the 6dp thickness (3dp), so the fill's
        // start and end always match the track's curve.)
        val progressCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(1), AppTheme.border(pinkBorder))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val overallText = TextView(this).apply {
            text = "0 of ${multiItems.count { !it.removed }} done • 0%"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        progressCard.addView(overallText)
        multiOverallText = overallText
        val bar = com.google.android.material.progressindicator.LinearProgressIndicator(this).apply {
            max = 100
            progress = 0
            setIndicatorColor(AppTheme.pick(pinkDark, 0xFFFF6FA5.toInt()))
            trackColor = AppTheme.progressTrack(0xFFF8BBD0.toInt())
            trackStopIndicatorSize = 0
            trackThickness = dp(6)
            trackCornerRadius = dp(3)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        progressCard.addView(bar)
        multiOverallBar = bar
        content.addView(progressCard)
        // Live summary card.
        val summary = TextView(this).apply {
            text = ""
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppTheme.text(pinkDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(AppTheme.bg(pinkCard))
                setStroke(dp(1), AppTheme.border(pinkBorder))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        content.addView(summary)
        multiSummaryText = summary
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(4) }
        }
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(listBox)
        content.addView(scroll)
        multiCompressListBox = listBox
        for (item in multiSnapshot().filter { !it.removed }) {
            item.rowViews = null
            listBox.addView(multiCompressRow(item))
        }
        // Bottom bar — FIXED: Back/Start + Add + Save All.
        // v0.1.227 (user 2026-12-02 11:28 IST): Cancel is GONE —
        // Back already stops the running queue (same function), so
        // its place is now Add: pick more videos into this queue.
        // New videos join as WAITING; a running worker picks them
        // up on its own, and if the worker is stopped, Back
        // becomes Start to run them.
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        // v0.1.219 (user 2026-12-01 16:48 IST): "Antha place la
        // Back Button vatchukalam, Previous page poi edha matikira
        // mari ok!" Pause and Stop are both gone (Stop and Cancel
        // did the same thing — full queue stops). This button is
        // Back (go to the Options screen to change something; the
        // queue stops when leaving this screen, videos go back to
        // Waiting, and Apply To All restarts them with the new
        // settings) while the worker is alive, and Start when it
        // is stopped and there are videos to (re)start.
        val backBtn = popupPillButton("Back", false) { if (multiWorkerAlive) showMultiBackWarning() else multiBackStart() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(4) }
        }
        val addBtn = popupPillButton("+ Add", false) {
            if (multiItems.count { !it.removed } >= multiMaxBatch) {
                toast("Batch is full — max $multiMaxBatch videos")
            } else {
                pickMultiThen { multiRefreshCompressList() }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
        val saveAllBtn = popupPillButton("Save All", true) { multiSaveAll() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 2f).apply { marginStart = dp(4) }
        }
        bottomBar.addView(backBtn)
        bottomBar.addView(addBtn)
        bottomBar.addView(saveAllBtn)
        content.addView(bottomBar)
        multiBackBtn = backBtn
        multiSaveAllBtn = saveAllBtn
        multiUpdateOverall()
        multiRefreshBottomBar()
        // Start the queue (unless it is already running — e.g. the
        // user came back from the Per Video screen mid-queue).
        if (!multiWorkerAlive && multiSnapshot().any { !it.removed && it.status == MultiStatus.WAITING }) {
            startMultiWorker()
        }
    }

    /** One Compress-screen row: thumbnail (tap = Play result or
     *  original) + name / meta / status + side button (progress
     *  fill / Save / Retry) + X for waiting items. */
    /** v0.1.227 (user 2026-12-02 11:29 IST): after adding videos
     *  from the Compress screen's Add button, append rows for the
     *  new items (they have rowViews == null — existing rows are
     *  untouched, so a running encode is never disturbed) and
     *  refresh the overall + bottom bar. A running worker picks
     *  up new WAITING videos on its own; if it is stopped, Back
     *  becomes Start (via multiRefreshBottomBar). */
    private fun multiRefreshCompressList() {
        for (item in multiSnapshot().filter { !it.removed && it.rowViews == null }) {
            multiCompressListBox?.addView(multiCompressRow(item))
        }
        multiUpdateOverall()
        multiRefreshBottomBar()
    }

    private fun multiCompressRow(item: MultiItem): LinearLayout {
        val (row, _) = multiRowCard()
        val (thumbBox, thumbImg, playBadge) = multiThumbBox(item) {
            try {
                val uri = if (item.status == MultiStatus.DONE && item.outFile != null) {
                    Uri.fromFile(item.outFile)
                } else {
                    item.sourceUri
                }
                showFullScreenPlayer(uri)
            } catch (_: Throwable) { }
        }
        row.addView(thumbBox)
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        val nameText = TextView(this).apply {
            text = item.name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val metaText = TextView(this).apply {
            text = multiMetaLine(item)
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val statusText = TextView(this).apply {
            text = "Waiting…"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        middle.addView(nameText)
        middle.addView(metaText)
        middle.addView(statusText)
        row.addView(middle)
        // Right column: X (waiting items only) above the button.
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                dp(96),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val removeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.END
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(dp(4), dp(0), dp(4), dp(2))
            isClickable = true
            isFocusable = true
            visibility = if (item.status == MultiStatus.WAITING) View.VISIBLE else View.GONE
            setOnClickListener {
                if (item.status == MultiStatus.WAITING) {
                    item.removed = true
                    // v0.1.270 (C5): the item's input is no longer
                    // a live job's file — drop its in-use
                    // registration.
                    try { CacheManager.unmarkInUse(item.file) } catch (_: Throwable) { }
                    recycleMultiThumb(item)
                    synchronized(multiItems) { multiItems.remove(item) }
                    multiCompressListBox?.removeView(row)
                    multiUpdateOverall()
                }
            }
        }
        right.addView(removeBtn)
        // Side button: FrameLayout (96x44) with a fill View + label.
        // The fill is a light-pink view whose width grows 0 -> 100%.
        val fillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(
                dp(10).toFloat(), dp(10).toFloat(),
                0f, 0f, 0f, 0f,
                dp(10).toFloat(), dp(10).toFloat()
            )
            setColor(AppTheme.pick(Color.parseColor("#F8BBD0"), Color.parseColor("#FF6FA5")))
        }
        val buttonBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            // % box track: visible in Dark (progressTrack), exact
            // #F5F5F5 in Light. Fill above is bright #FF6FA5 in
            // Dark so progress reads clearly on this track.
            setColor(AppTheme.progressTrack(Color.parseColor("#F5F5F5")))
            setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
        }
        val sideButton = FrameLayout(this).apply {
            background = buttonBg
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(44)).apply { topMargin = dp(2) }
            isClickable = true
            isFocusable = true
        }
        val fillView = View(this).apply {
            background = fillBg
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        val buttonLabel = TextView(this).apply {
            text = "0%"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        sideButton.addView(fillView)
        sideButton.addView(buttonLabel)
        right.addView(sideButton)
        row.addView(right)
        item.rowViews = MultiRowViews(
            row, thumbImg, playBadge, nameText, metaText, statusText,
            sideButton, fillView, buttonLabel, fillBg, buttonBg, removeBtn
        )
        multiStyleButton(item)
        multiRefreshRowText(item)
        return row
    }

    /** Set the side button's look + tap action from the item's
     *  state. WAITING: "0%". COMPRESSING: fill + "%". DONE:
     *  solid pink "Save" (or green "Saved ✓"). FAILED: red
     *  "Retry". CANCELLED: grey "Retry" (v0.1.218: a cancelled
     *  video can be retried, like a failed one — the row's status
     *  text still says "Cancelled"). */
    private fun multiStyleButton(item: MultiItem) {
        val rv = item.rowViews ?: return
        val label = rv.buttonLabel
        val fill = rv.buttonFill
        val bg = rv.buttonBg
        val btn = rv.sideButton
        when (item.status) {
            MultiStatus.WAITING -> {
                bg.setColor(AppTheme.progressTrack(Color.parseColor("#F5F5F5")))
                bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
                fill.visibility = View.GONE
                label.text = "0%"
                label.setTextColor(getColor(R.color.femilaa_text))
                btn.setOnClickListener(null)
                btn.isClickable = false
            }
            MultiStatus.COMPRESSING -> {
                bg.setColor(AppTheme.progressTrack(Color.parseColor("#F5F5F5")))
                bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
                fill.visibility = View.VISIBLE
                // (v0.1.277 V-M6): probe failed and no tick yet —
                // no fake "0%" on the button either ("…" until
                // the first real tick sets a %).
                label.text = if (item.durationMs <= 0L && item.progress <= 0) "…" else "${item.progress}%"
                label.setTextColor(getColor(R.color.femilaa_text))
                btn.setOnClickListener(null)
                btn.isClickable = false
            }
            MultiStatus.DONE -> {
                if (item.saving) {
                    // V-H2: a Save tap is already running for this
                    // row — show it and take no more taps.
                    bg.setColor(AppTheme.bg(Color.parseColor("#F5F5F5")))
                    bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
                    fill.visibility = View.GONE
                    label.text = "Saving…"
                    label.setTextColor(getColor(R.color.femilaa_text_secondary))
                    btn.setOnClickListener(null)
                    btn.isClickable = false
                } else if (item.saved) {
                    bg.setColor(AppTheme.bg(Color.parseColor("#E8F5E9")))
                    bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#66BB6A")))
                    fill.visibility = View.GONE
                    label.text = "Saved ✓"
                    label.setTextColor(AppTheme.text(Color.parseColor("#2E7D32")))
                    btn.setOnClickListener(null)
                    btn.isClickable = false
                } else if (item.alreadyOptimized) {
                    // (audit M-V2): already optimized = the output IS
                    // the untouched original. No Save button — saving
                    // it would write a byte-identical copy named
                    // *_compressed. Same green "done" look as Saved.
                    bg.setColor(AppTheme.bg(Color.parseColor("#E8F5E9")))
                    bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#66BB6A")))
                    fill.visibility = View.GONE
                    label.text = "Already ✓"
                    label.setTextColor(AppTheme.text(Color.parseColor("#2E7D32")))
                    btn.setOnClickListener(null)
                    btn.isClickable = false
                } else {
                    bg.setColor(AppTheme.bg(pinkDark))
                    bg.setStroke(0, AppTheme.border(pinkDark))
                    fill.visibility = View.GONE
                    label.text = "Save"
                    label.setTextColor(AppTheme.text(Color.WHITE))
                    btn.isClickable = true
                    btn.setOnClickListener { multiSaveItem(item) }
                }
            }
            MultiStatus.FAILED -> {
                bg.setColor(AppTheme.bg(Color.WHITE))
                bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#D32F2F")))
                fill.visibility = View.GONE
                label.text = "Retry"
                label.setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
                btn.isClickable = true
                btn.setOnClickListener { multiRetryItem(item) }
            }
            MultiStatus.CANCELLED -> {
                bg.setColor(AppTheme.bg(Color.parseColor("#F5F5F5")))
                bg.setStroke(dp(1), AppTheme.border(Color.parseColor("#E0E0E0")))
                fill.visibility = View.GONE
                label.text = "Retry"
                label.setTextColor(getColor(R.color.femilaa_text_secondary))
                btn.isClickable = true
                btn.setOnClickListener { multiRetryItem(item) }
            }
        }
    }

    /** Move the fill inside the button to [frac] (0.0-1.0) and set
     *  the % label. Only touches this row's tiny fill view — the
     *  list is never rebuilt on progress ticks. */
    private fun multiSetButtonProgress(item: MultiItem, frac: Float) {
        val rv = item.rowViews ?: return
        if (item.status != MultiStatus.COMPRESSING) return
        val w = (dp(96) * frac.coerceIn(0f, 1f)).toInt()
        val lp = rv.buttonFill.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w) {
            lp.width = w
            rv.buttonFill.layoutParams = lp
        }
        // (v0.1.277 V-M6): probe failed and still no real % —
        // keep the "…" label instead of a fake "0%".
        rv.buttonLabel.text = if (item.durationMs <= 0L && item.progress <= 0) "…" else "${item.progress}%"
    }

    /** Refresh a row's name / meta / status text from the item. */
    private fun multiRefreshRowText(item: MultiItem) {
        val rv = item.rowViews ?: return
        if (item.status == MultiStatus.DONE && item.outFile != null && item.outSize >= 0) {
            val before = FileUtils.formatSize(item.size)
            val after = FileUtils.formatSize(item.outSize)
            rv.metaText.text = "$before → $after"
            if (item.alreadyOptimized) {
                rv.statusText.text = "Already optimized"
                rv.statusText.setTextColor(AppTheme.text(Color.parseColor("#2E7D32")))
            } else {
                val pct = if (item.size > 0) ((1.0 - item.outSize.toDouble() / item.size.toDouble()) * 100.0).toInt() else 0
                // V-M4 (option C): show the CRF really used.
                rv.statusText.text = if (item.effectiveCrf > 0) "Done • $after • CRF ${item.effectiveCrf} • $pct% smaller"
                else "Done • $after • $pct% smaller"
                rv.statusText.setTextColor(AppTheme.text(Color.parseColor("#2E7D32")))
            }
        } else {
            rv.metaText.text = multiMetaLine(item)
            when (item.status) {
                MultiStatus.WAITING -> {
                    rv.statusText.text = "Waiting…"
                    rv.statusText.setTextColor(getColor(R.color.femilaa_text_secondary))
                }
                MultiStatus.COMPRESSING -> {
                    // v0.1.224 (user 2026-12-02): ONE attempt per
                    // video — no ladder, no "Attempt 2" label. The
                    // status is just "Compressing…" again.
                    // (v0.1.277 V-M6): probe failed (durationMs 0)
                    // — the engine never sends a % for this video,
                    // so the row would sit at 0% looking frozen.
                    // Show "Preparing…" until the first real tick
                    // arrives (progress > 0 flips it to
                    // "Compressing…", so a late probe success
                    // still shows live progress).
                    val smart = if (multiEffectiveQuality(item) == "Smart") "Smart… " else ""
                    rv.statusText.text = if (item.durationMs <= 0L && item.progress <= 0) {
                        "Preparing…"
                    } else {
                        "${smart}Compressing…"
                    }
                    rv.statusText.setTextColor(AppTheme.text(pinkDark))
                }
                MultiStatus.FAILED -> {
                    rv.statusText.text = "Failed: ${item.failReason}"
                    rv.statusText.setTextColor(AppTheme.text(Color.parseColor("#D32F2F")))
                }
                MultiStatus.CANCELLED -> {
                    rv.statusText.text = "Cancelled"
                    rv.statusText.setTextColor(getColor(R.color.femilaa_text_secondary))
                }
                else -> {}
            }
        }
        // X is only for waiting items.
        rv.removeBtn.visibility = if (item.status == MultiStatus.WAITING) View.VISIBLE else View.GONE
    }

    /** Full row refresh (status transitions): style + text. */
    private fun multiUpdateRow(item: MultiItem) {
        multiStyleButton(item)
        multiRefreshRowText(item)
    }

    /** Progress tick: fill + % + status (with ETA). Cheap — only
     *  this row's views. */
    private fun multiUpdateRowProgress(item: MultiItem) {
        multiSetButtonProgress(item, item.progress / 100f)
        multiRefreshRowText(item)
    }

    /** Overall bar + text + summary + notification. Called on
     *  every progress tick and on transitions. */
    private fun multiUpdateOverall() {
        val items = multiSnapshot().filter { !it.removed }
        if (items.isEmpty()) return
        val total = items.size
        val processed = items.count { it.status == MultiStatus.DONE || it.status == MultiStatus.FAILED || it.status == MultiStatus.CANCELLED }
        val current = items.firstOrNull { it.status == MultiStatus.COMPRESSING }
        // v0.1.222: the overall bar uses item.overallFrac
        // (scaled by ladder attempts, monotonic) — NOT the
        // per-video raw %, which resets at a new attempt.
        val frac = ((processed.toDouble() + (current?.overallFrac?.toDouble() ?: 0.0)) / total.toDouble()).coerceIn(0.0, 1.0)
        val pct = (frac * 100).toInt()
        // v0.1.268 (user 2026-12-04 19:35 IST): live % in the
        // Multi notification, like the other tools — the service
        // throttles to integer-% changes; no-op when not running.
        // V-M7: skip the post once the worker is dead — the
        // finally block calls this after stopping the service, and
        // stopService is async, so an unguarded post here
        // re-created a stale ongoing 4101 notification ("…100%")
        // with nothing left to ever cancel it.
        if (multiWorkerAlive) MultiCompressService.updateProgress(pct)
        multiOverallBar?.progress = pct
        // v0.1.222: ETA REMOVED (user 2026-12-01 19:19 IST,
        // "ETA set aagala.. Remove panitalam").
        multiOverallText?.text = "$processed of $total done • $pct%"
        // Live summary: total in -> done out, saved % on done videos.
        val totalIn = items.sumOf { if (it.size > 0) it.size else 0L }
        val doneItems = items.filter { it.status == MultiStatus.DONE }
        val doneIn = doneItems.sumOf { if (it.size > 0) it.size else 0L }
        val doneOut = doneItems.sumOf { if (it.outSize >= 0) it.outSize else 0L }
        multiSummaryText?.text = if (doneItems.isEmpty()) {
            "$total videos • ${FileUtils.formatSize(totalIn)} • Waiting for the first result…"
        } else {
            val savedPct = if (doneIn > 0) ((1.0 - doneOut.toDouble() / doneIn.toDouble()) * 100.0).toInt() else 0
            "$total videos • ${FileUtils.formatSize(totalIn)} → ${FileUtils.formatSize(doneOut)} • Saved $savedPct%"
        }
        // Save All is enabled only when a done, unsaved, NOT
        // already-optimized video exists (audit M-V2: an
        // already-optimized row has nothing to save).
        val canSave = doneItems.any { !it.saved && !it.saving && !it.alreadyOptimized }
        multiSaveAllBtn?.let { btn ->
            btn.isEnabled = canSave
            btn.alpha = if (canSave) 1f else 0.5f
        }
        // v0.1.228: the notification is a static "Compressing
        // videos…" (no progress bar, no per-second updates), so
        // there is nothing to update here any more.
    }

    private fun multiRefreshBottomBar() {
        // v0.1.219 (user 2026-12-01 16:48 IST): "Antha place la
        // Back Button vatchukalam, Previous page poi edha matikira
        // mari ok!" This button is Back (go to the Options screen
        // to change something) while the worker is alive, and Start
        // when it is stopped and there are WAITING or CANCELLED
        // videos to (re)start.
        val waiting = multiItems.any { !it.removed && (it.status == MultiStatus.WAITING || it.status == MultiStatus.CANCELLED) }
        multiBackBtn?.let { btn ->
            when {
                multiWorkerAlive -> {
                    btn.text = "Back"
                    btn.isEnabled = true
                    btn.alpha = 1f
                }
                waiting -> {
                    btn.text = "Start"
                    btn.isEnabled = true
                    btn.alpha = 1f
                }
                else -> {
                    // v0.1.225 (Multi audit, HIGH): Back stays ENABLED
                    // even when the queue is finished — the user must
                    // always be able to go back to Options. (It was
                    // disabled here, trapping the user on the Compress
                    // screen with only X, which discards the queue.)
                    btn.text = "Back"
                    btn.isEnabled = true
                    btn.alpha = 1f
                }
            }
        }
        // v0.1.227: Cancel is gone (Back already stops the
        // running queue) — its place is the Add button, which
        // stays enabled; the full-batch case is caught in its
        // onClick with a toast.
    }

    // ---- Worker (sequential, one by one — NO parallel) ----

    /** v0.1.228: ask for POST_NOTIFICATIONS (Android 13+) when
     *  compress starts, so the "compress is running" notification
     *  actually shows. No-op on older Android or when already
     *  granted. The result is ignored — the foreground-service
     *  notification posts either way. */
    // v0.1.247 (user 2026-12-02 19:11 IST): renamed from
    // requestMultiNotifPermission — the permission was ONLY asked
    // in Multi, so opening Quick / Smart / Advanced FIRST never
    // asked and no notification appeared. Now called from
    // showSingleCompressNotification, so the FIRST compress in ANY
    // tool asks for it (no-op once granted).
    private fun requestCompressNotifPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        pickerFlowActive = true
        try {
            multiNotifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Throwable) {
            pickerFlowActive = false
        }
    }

    // v0.1.245 (user 2026-12-02 18:45 IST): simple notification for
    // single-video compress (Advanced + Smart) — "During Compress
    // apo.. Notification venum".
    // v0.1.267 (user report 2026-12-04 19:24 IST): a 2.5hr MP4→MOV
    // convert died midway — the old plain NotificationManager
    // notification could NOT stop Android killing the process in
    // the background. Now a real foreground service
    // (SingleCompressService, mediaProcessing — same as Multi), so
    // Quick / Smart / Advanced / Convert / Rotate / Audio / Crop
    // keep running when the user switches apps. POST_NOTIFICATIONS
    // is still asked here (no-op once granted, no-op on
    // Android < 13); the launcher callback re-posts the service
    // notification once granted. Static text, no progress bar —
    // "compress is running" is enough. Stopped when the encode
    // finishes / is cancelled / the Activity is destroyed, so no
    // stale notification stays.
    private fun showSingleCompressNotification(
        text: String,
        onCancel: ((Boolean) -> Unit)? = null
    ) {
        // v0.1.350: register this run's Cancel/timeout handler.
        // A re-post after the notification-permission grant
        // passes no handler and must keep the run's own.
        if (onCancel != null) {
            singleCancelHandler = onCancel
        } else if (singleCancelHandler == null) {
            singleCancelHandler = { timeout -> cancelSingleRun(timeout) }
        }
        SingleCompressService.timeoutHandler = {
            runOnUiThread { singleCancelHandler?.invoke(true) }
        }
        // v0.1.247 (user 2026-12-02 19:11 IST): ask for the
        // permission HERE — the user found it was only asked in
        // Multi, so opening Quick / Smart / Advanced first never
        // asked and no notification appeared. Requesting here covers
        // every tool that shows a notification (no-op once granted,
        // and a no-op on Android < 13).
        // v0.1.252: remember the text — if the permission dialog is
        // still up, this notify() is dropped, and the launcher
        // callback re-posts it once the user grants.
        singleNotifActive = true
        singleNotifText = text
        requestCompressNotifPermission()
        try {
            SingleCompressService.start(this, text)
            singleNotifFallback = false
        } catch (t: Throwable) {
            // v0.1.269 (user report 2026-12-04 20:35 IST:
            // "Notification permissions kotutha first time
            // mattu.. Notifications varala" — Convert test):
            // if the service fails to start for ANY reason, the
            // old try/catch swallowed it silently — no
            // notification, no error. Fall back to the plain
            // NotificationManager post (v0.1.245 behaviour) so
            // the user ALWAYS sees the progress; background
            // protection is lost in that case, but visibility
            // is not. The failure is also logged for diagnosis.
            android.util.Log.e("Femilaa", "SingleCompressService start failed, falling back to plain notification", t)
            singleNotifFallback = true
            postPlainSingleNotification(text)
        }
        verifySingleNotificationShown()
    }

    // v0.1.269: VERIFY the notification actually appeared (user
    // 2026-12-04 20:46 IST: "Notification perfect a work
    // aaganum.. Enanu analyze pani Fix panu"). The 20:35 report
    // (Convert, permission granted, no notification on first run,
    // correct after app close + retry) had NO visible error —
    // a service-start failure is swallowed silently. 2s after
    // start, if the encode is still running and the service is
    // NOT alive and the 4102 notification is not among the
    // active ones, post the plain fallback. The isRunning guard
    // means a slow service start never triggers a duplicate;
    // hide() stops the service first, so the fallback cancel
    // there can never remove a live service notification.
    private fun verifySingleNotificationShown() {
        Handler(Looper.getMainLooper()).postDelayed({
            if (!singleNotifActive) return@postDelayed
            if (SingleCompressService.isRunning()) return@postDelayed
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val showing = nm.activeNotifications.any { it.id == 4102 }
                if (!showing) {
                    android.util.Log.e("Femilaa", "Single notification not showing after 2s, posting plain fallback")
                    singleNotifFallback = true
                    postPlainSingleNotification(singleNotifText)
                }
            } catch (_: Throwable) {
            }
        }, 2000)
    }
    // W-M5: plain-notification fallback for Multi (same pattern
    // as postPlainSingleNotification) — same channel / ID / text as
    // the Multi service notification.
    private fun postPlainMultiNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    MultiCompressService.CHANNEL_ID, "Multi Compress",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            val intent = Intent(this, VideoToolsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelIntent = Intent(this, VideoToolsActivity::class.java).apply {
                action = MultiCompressService.ACTION_CANCEL
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("femilaa_cancel", "multi")
            }
            val cancelPi = PendingIntent.getActivity(
                this, 12, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, MultiCompressService.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Femilaa — Multi Compress")
                .setContentText(multiNotifText)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            nm.notify(MultiCompressService.NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }

    // W-M5: 2 s verify, mirroring verifySingleNotificationShown —
    // if the queue is still running and the service is NOT alive
    // and 4101 is not showing, post the plain fallback.
    private fun verifyMultiNotificationShown() {
        Handler(Looper.getMainLooper()).postDelayed({
            if (!multiNotifActive) return@postDelayed
            if (MultiCompressService.isRunning()) return@postDelayed
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val showing = nm.activeNotifications.any { it.id == MultiCompressService.NOTIF_ID }
                if (!showing) {
                    android.util.Log.e("Femilaa", "Multi notification not showing after 2s, posting plain fallback")
                    multiNotifFallback = true
                    postPlainMultiNotification()
                }
            } catch (_: Throwable) {
            }
        }, 2000)
    }

    private fun hideSingleCompressNotification() {
        singleNotifActive = false
        singleCancelHandler = null
        SingleCompressService.timeoutHandler = null
        try {
            SingleCompressService.stop(this)
        } catch (_: Throwable) {
        }
        // Only cancel the plain post when the fallback was the
        // one showing — cancelling the service's own foreground
        // notification ID while it runs can break the service.
        // Race fix (2026-12-06 audit): stopService is async — if
        // the service started in between (slow start after the 2 s
        // verify posted the fallback), cancelling 4102 here would
        // kill the live foreground notification. Cancel the plain
        // post only when the service is NOT running.
        if (singleNotifFallback && !SingleCompressService.isRunning()) {
            singleNotifFallback = false
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(4102)
            } catch (_: Throwable) {
            }
        }
    }

    // v0.1.269: plain-notification fallback for the single
    // compress notification (see the catch in
    // showSingleCompressNotification). Same channel / ID / text
    // as the service notification, static text (no live % —
    // the % path lives in the service).
    private fun postPlainSingleNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    "femilaa_compress", "Compress",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            val intent = Intent(this, VideoToolsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelIntent = Intent(this, VideoToolsActivity::class.java).apply {
                action = SingleCompressService.ACTION_CANCEL
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("femilaa_cancel", "single")
            }
            val cancelPi = PendingIntent.getActivity(
                this, 11, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, "femilaa_compress")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Femilaa — Compress Video")
                .setContentText(text)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            nm.notify(4102, notif)
        } catch (_: Throwable) {
        }
    }

    // v0.1.267: "done" notification — posted ONLY when an encode
    // finished while the app is in the background (activityVisible
    // is false). In the foreground the result screen is already
    // showing, so a notification would be noise. Tap returns to
    // Video Tools where the result screen is waiting.
    private fun notifyEncodeDoneIfBackground(title: String, text: String) {
        // Notification nit (2026-12-06 audit): onPause clears
        // activityVisible while a system picker / permission dialog
        // is up — an encode finishing then must not post a "done"
        // notification for a flow the user is still inside.
        if (activityVisible || pickerFlowActive) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    "femilaa_compress", "Compress",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(channel)
            }
            val intent = Intent(this, VideoToolsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, "femilaa_compress")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(doneNotifId, notif)
        } catch (_: Throwable) {
        }
    }

    private fun startMultiWorker() {
        if (multiWorkerAlive) return
        if (!engineGuard()) return
        if (multiSnapshot().none { !it.removed && it.status == MultiStatus.WAITING }) return
        multiCancelled = false
        multiWorkerAlive = true
        val workerGen = ++multiWorkerGeneration
        // v0.1.350: foreground-service timeout cancels the
        // queue safely (same path as notification Cancel).
        MultiCompressService.timeoutHandler = {
            runOnUiThread { cancelMultiRun(timeout = true) }
        }
        // v0.1.228: ask for the notification permission (Android
        // 13+) so the "compress is running" notification actually
        // shows. Only asked once — if already granted (or on older
        // Android) this does nothing. (v0.1.247: renamed to
        // requestCompressNotifPermission.)
        requestCompressNotifPermission()
        // W-M5: start the service like the Single path — try/catch
        // + plain fallback + a 2 s verify, so a failed start can
        // never leave a long queue with no notification at all.
        multiNotifActive = true
        multiNotifText = "Compressing videos…"
        try {
            MultiCompressService.start(this)
            multiNotifFallback = false
        } catch (t: Throwable) {
            android.util.Log.e("Femilaa", "MultiCompressService start failed, falling back to plain notification", t)
            multiNotifFallback = true
            postPlainMultiNotification()
        }
        verifyMultiNotificationShown()
        runOnUiThread { multiRefreshBottomBar() }
        Thread {
            try {
                while (!multiCancelled) {
                    if (isDestroyed || isFinishing) break
                    // The overlay must still be the Multi Compress
                    // screen — if the user left (X), stop. (Between
                    // screens the overlay is rebuilt, but the worker
                    // only runs on the Compress screen, which is
                    // never rebuilt mid-queue.)
                    if (toolOverlay !== multiRoot) break
                    val next = synchronized(multiItems) {
                        multiItems.firstOrNull { !it.removed && it.status == MultiStatus.WAITING }
                    } ?: break
                    multiProcessItem(next)
                }
            } catch (_: Throwable) {
            } finally {
                // Only the CURRENT worker generation may clear the
                // shared state — a cancelled worker finishing late
                // must not stop a restarted queue's service/flags.
                val isCurrentWorker = workerGen == multiWorkerGeneration
                if (isCurrentWorker) {
                    multiWorkerAlive = false
                    multiNotifActive = false
                    MultiCompressService.timeoutHandler = null
                    try { MultiCompressService.stop(this) } catch (_: Throwable) { }
                }
                // W-M5: the plain fallback (if it was the one
                // showing) is cancelled here — the service stop
                // above is async, so this runs only when the
                // fallback owns 4101.
                if (isCurrentWorker && multiNotifFallback) {
                    multiNotifFallback = false
                    try {
                        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(4101)
                    } catch (_: Throwable) { }
                }
                runOnUiThread {
                    if (!isCurrentWorker) return@runOnUiThread
                    val finishedQueue = !multiCancelled && multiSnapshot().none { !it.removed && it.status == MultiStatus.WAITING }
                    val done = multiSnapshot().count { !it.removed && it.status == MultiStatus.DONE }
                    val failed = multiSnapshot().count { !it.removed && it.status == MultiStatus.FAILED }
                    // V-H3: a finished queue posts a done
                    // notification when the app is in the background
                    // (a background Toast is suppressed on Android
                    // 12+) — posted BEFORE the destroyed check, so
                    // a queue that finished just as the activity
                    // went away still signals the user.
                    if (finishedQueue && (done > 0 || failed > 0)) {
                        notifyEncodeDoneIfBackground(
                            "Multi compress complete",
                            "$done done" + if (failed > 0) ", $failed failed" else ""
                        )
                    }
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    multiUpdateOverall()
                    multiRefreshBottomBar()
                    if (finishedQueue) {
                        toast("Multi compress finished — $done done" + if (failed > 0) ", $failed failed" else "")
                    }
                }
            }
        }.start()
    }

    /** Wait for an encode's latch; if Cancel was tapped, cancel
     *  the engine and give it up to 10s to report back. Returns
     *  false when the wait was abandoned (cancelled /
     *  destroyed). */
    private fun multiAwaitLatch(latch: CountDownLatch): Boolean {
        var waitedAfterCancel = 0L
        while (true) {
            if (latch.await(1, TimeUnit.SECONDS)) return true
            if (multiCancelled) {
                try { VideoCompressor.cancel(VideoCompressor.OWNER_MULTI) } catch (_: Throwable) { }
                try { VideoToolsEngine.cancel(VideoCompressor.OWNER_MULTI) } catch (_: Throwable) { }
                waitedAfterCancel += 1000
                if (waitedAfterCancel >= 10_000) return false
            }
            if (isDestroyed || isFinishing) return false
        }
    }

    private fun multiProcessItem(item: MultiItem) {
        // v0.1.364 (M12): storage precheck per video — a full
        // disk fails this row honestly at once (the queue still
        // tries the next, possibly smaller, video) instead of
        // encoding into ENOSPC.
        if (!CacheManager.hasSpaceFor(this, item.file.length())) {
            item.status = MultiStatus.FAILED
            item.failReason = "Not enough storage — free some space and try again"
            item.progress = 0
            item.overallFrac = 0f
            runOnUiThread { multiUpdateRow(item); multiUpdateOverall() }
            return
        }
        item.status = MultiStatus.COMPRESSING
        item.progress = 0
        item.overallFrac = 0f
        runOnUiThread { multiUpdateRow(item); multiUpdateOverall() }
        val quality = multiEffectiveQuality(item)
        val codec = multiEffectiveCodec(item)
        val res = multiEffectiveRes(item)
        val ext = if (codec == VideoCompressor.Codec.H265) "mkv" else "mp4"
        val outFile = protectResult(File(cacheDir, "femilaa_multi_${System.currentTimeMillis()}_${System.nanoTime() % 100000}.$ext"))
        var doneOk = false
        var doneNote = ""
        var leaveCancelSent = false
        // v0.1.224 (user 2026-12-02): ONE attempt per video —
        // multiple attempts irritate users ("Attempt 2" + progress
        // reset). The single CRF is the stronger of the user's
        // quality and the bitrate-based Smart CRF, so ONE encode
        // saves meaningfully even for already-compressed
        // (low-bitrate) videos. For high-bitrate videos the user's
        // CRF wins (quality as chosen). No ladder, no attempts.
        val baseCrf = if (quality == "Smart") multiSmartCrf(item) else multiCrfFor(quality)
        var crf = maxOf(baseCrf, multiSmartCrf(item))
        // v0.1.231 (user 2026-12-02 12:24 IST, revised 12:28 IST:
        // "Auto va fast ila.. Balance or fast Edhunalu best edhuvo
        // adhu"): if the user picked Ultra Slow but the video is
        // low-bitrate (Smart CRF 38, <500 kbps), Ultra Slow is
        // USELESS — the preset barely changes the size, but takes
        // 7x longer (phone test: same size in 45 min vs 6 min).
        // So at PROCESS time, the app automatically uses Balance
        // or Fast — whichever is BEST for THIS video. Long videos
        // (>3 min): Fast (veryfast) — the time saving is big and
        // the size difference vs Balance is negligible. Short
        // videos: Balance (fast) — the time difference is small,
        // and Balance gives a slightly smaller file. NOT
        // hardcoded to Fast — the app picks the best one. Only
        // low-bitrate videos are switched; high-bitrate videos
        // still use veryslow (where Ultra Slow actually helps).
        // No warning popup, no asking — the app just does what's
        // best.
        val effectivePreset: String = when {
            multiPreset != "Ultra Slow" -> multiPresetFfmpeg()
            multiSmartCrf(item) < 38 -> "veryslow"
            item.durationMs > 180000L -> "veryfast"
            else -> "fast"
        }
        // v0.1.229: Ultra Slow CRF +2 — only when ACTUALLY using
        // veryslow. When auto-switched to Fast/Balance (above),
        // the CRF stays at the v0.1.224 max() value (no +2),
        // because we're not using veryslow any more.
        if (effectivePreset == "veryslow" && multiPreset == "Ultra Slow") crf = minOf(crf + 2, 40)
        // V-M4: record the CRF this video really encoded at.
        item.effectiveCrf = crf
        // Effective FFmpeg preset for this video (see above).
        val ffmpegPreset = effectivePreset
        val onProgress: (Int) -> Unit = { p ->
            // The user left the Multi screen (X) while this video
            // was encoding: stop the encode now instead of letting
            // the whole video finish unseen. The item goes back to
            // WAITING below and the worker stops.
            if (!leaveCancelSent && toolOverlay !== multiRoot) {
                leaveCancelSent = true
                try { VideoCompressor.cancel(VideoCompressor.OWNER_MULTI) } catch (_: Throwable) { }
            }
            val pct = p.coerceIn(0, 100)
            // v0.1.224: ONE encode, so the % is just the raw %
            // (0→100%) and the overall frac is pct/100 — no ladder
            // scaling, no sharp-drop detection, no "Attempt 2".
            item.progress = pct
            item.overallFrac = (pct / 100f).coerceIn(0f, 1f)
            runOnUiThread {
                multiUpdateRowProgress(item)
                multiUpdateOverall()
            }
        }
        // Hold the engine lock for the whole encode so a thumbnail
        // extraction never runs during a compress.
        multiEngineLock.lock()
        try {
            // v0.1.224 (user 2026-12-02): ONE encode per video —
            // the ladder (compressBest) is gone because multiple
            // attempts irritate users. compressWithResolution does
            // exactly one encode at the single smart CRF computed
            // above (max of the user's quality and the bitrate-based
            // Smart CRF), with the Multi SPEED preset threaded
            // through. If the one encode does not save, the
            // post-encode branches below mark it "Already
            // optimized" — no retry, no second attempt.
            val latch = CountDownLatch(1)
            VideoCompressor.compressWithResolution(
                item.file.absolutePath, outFile.absolutePath,
                crf, codec, res,
                preset = ffmpegPreset,
                owner = VideoCompressor.OWNER_MULTI,
                onProgress = onProgress,
                onDone = { ok, note ->
                    doneOk = ok
                    doneNote = note
                    latch.countDown()
                }
            )
            multiAwaitLatch(latch)
        } catch (t: Throwable) {
            doneOk = false
            doneNote = t.message ?: "Video engine failed to start"
        } finally {
            try { multiEngineLock.unlock() } catch (_: Throwable) { }
        }
        if (isDestroyed || isFinishing) {
            // v0.1.260 (audit L-V3): the activity went away while the
            // encode was running — stop here instead of falling
            // through and marking this item FAILED.
            return
        }
        if (multiCancelled) {
            // v0.1.218: FULL Cancel — this video is CANCELLED
            // (grey "Cancelled" state, Retry on its side button),
            // not Waiting. (v0.1.227: the Cancel button is gone —
            // multiCancelled is now set only by onDestroy — but
            // this branch stays as the safe path.) The partial
            // output is dropped.
            try { outFile.delete() } catch (_: Throwable) { }
            item.status = MultiStatus.CANCELLED
            item.progress = 0
            item.overallFrac = 0f
            runOnUiThread { multiUpdateRow(item); multiUpdateOverall() }
            return
        }
        if (toolOverlay !== multiRoot) {
            // The user left the Multi Compress screen (Back or X):
            // back to Waiting so the user can Start again; the
            // partial output is dropped. (A video restarts from 0%
            // on Start — FFmpeg cannot resume a partial encode.)
            try { outFile.delete() } catch (_: Throwable) { }
            item.status = MultiStatus.WAITING
            item.progress = 0
            item.overallFrac = 0f
            runOnUiThread { multiUpdateRow(item); multiUpdateOverall() }
            return
        }
        if (doneOk && outFile.exists() && outFile.length() > 0 && outFile.length() < item.size) {
            item.outFile = outFile
            item.outSize = outFile.length()
            item.alreadyOptimized = false
            item.status = MultiStatus.DONE
            item.progress = 100
            item.overallFrac = 1f
        } else if (doneOk && outFile.exists() && outFile.length() > 0) {
            // Safety net: the encode said OK but the output is
            // NOT smaller than the input (bigger or same size).
            // Never hand back a bigger file — keep the ORIGINAL and
            // show "Already optimized".
            try { outFile.delete() } catch (_: Throwable) { }
            item.outFile = item.file
            item.outSize = item.size
            item.alreadyOptimized = true
            item.status = MultiStatus.DONE
            item.progress = 100
            item.overallFrac = 1f
        } else if (!doneOk && doneNote.contains("already as small as it gets")) {
            // The single encode could not shrink it at all: keep the
            // ORIGINAL (never bigger) and show "Already optimized".
            item.outFile = item.file
            item.outSize = item.size
            item.alreadyOptimized = true
            item.status = MultiStatus.DONE
            item.progress = 100
            item.overallFrac = 1f
        } else {
            item.status = MultiStatus.FAILED
            item.failReason = doneNote.ifEmpty { "Compress failed" }.take(120)
            item.progress = 0
            item.overallFrac = 0f
        }
        runOnUiThread { multiUpdateRow(item); multiUpdateOverall() }
    }

    /** Stop / Start (v0.1.219, user 2026-12-01 16:44–16:45 IST):
     *  "Pause button thva ila I think because 0 thana varuthu.."
     *  + "Instead of pass.. Stop button vatchukalam" + "Full queue
     *  stop aagum". Pause is GONE — resume restarted from 0%, so
     *  it was pointless. This button is Stop while the worker is
     *  alive (stops the current encode NOW and the FULL queue;
     *  the interrupted video goes back to WAITING in
     *  multiProcessItem and the worker loop exits) and Start when
     *  it is stopped (CANCELLED videos go back to Waiting first,
     *  then the queue starts). */
    /** Back / Start (v0.1.219, user 2026-12-01 16:48 IST): "Antha
     *  place la Back Button vatchukalam, Previous page poi edha
     *  matikira mari ok!" While the worker is alive, Back goes to
     *  the Options screen so the user can change something — the
     *  queue stops when leaving this screen (the worker loop
     *  breaks on toolOverlay !== multiRoot, the current video goes
     *  back to Waiting in multiProcessItem), and Apply To All
     *  restarts it with the new settings. When the worker is
     *  stopped, this button is Start (CANCELLED videos go back to
     *  Waiting first, then the queue starts). */
    private fun multiBackStart() {
        if (!multiWorkerAlive) {
            // Worker is stopped and videos are waiting or
            // cancelled: Start. Cancelled videos go back to
            // Waiting first (v0.1.218: full Cancel/restart).
            val restartable = multiSnapshot().filter { !it.removed && (it.status == MultiStatus.WAITING || it.status == MultiStatus.CANCELLED) }
            if (restartable.isNotEmpty()) {
                for (item in restartable) {
                    if (item.status == MultiStatus.CANCELLED) {
                        item.status = MultiStatus.WAITING
                        item.progress = 0
                        item.overallFrac = 0f
                        item.failReason = ""
                        runOnUiThread { multiUpdateRow(item) }
                    }
                }
                startMultiWorker()
                return
            }
            // v0.1.225 (Multi audit, HIGH): nothing to (re)start —
            // the queue is finished. Back goes to the Options screen
            // (it used to do nothing here, which is why the button
            // was disabled and the user was trapped).
            showMultiOptionsScreen()
            return
        }
        // Back: go to the Options screen (previous page) to change
        // something. Leaving this screen stops the queue (see
        // above); the videos stay Waiting.
        showMultiOptionsScreen()
    }

    // v0.1.227 (user 2026-12-02 11:28 IST): multiCancelAll is
    // GONE — Cancel was the same function as Back (both stop the
    // running queue), so the button was replaced by Add. The
    // multiCancelled flag + its checks stay (onDestroy still
    // sets it), and CANCELLED videos can still be retried.

    private fun multiRetryItem(item: MultiItem) {
        // v0.1.218: Retry works for CANCELLED too (not just
        // FAILED) — a cancelled video can be retried from its
        // side button, like a failed one.
        if (item.status != MultiStatus.FAILED && item.status != MultiStatus.CANCELLED) return
        item.status = MultiStatus.WAITING
        item.progress = 0
        item.overallFrac = 0f
        item.failReason = ""
        runOnUiThread { multiUpdateRow(item); multiUpdateOverall() }
        // The running worker's loop picks up WAITING items on its
        // own; if it already finished, start it again.
        if (!multiWorkerAlive) startMultiWorker()
    }

    // ---- Save (never auto-save: only on Save / Save All) ----

    private fun multiOutputName(item: MultiItem, ext: String): String {
        val base = item.name.substringBeforeLast('.', item.name)
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .takeIf { it.isNotEmpty() } ?: "video"
        return "${base}_compressed.$ext"
    }

    private fun multiSaveItem(item: MultiItem) {
        val out = item.outFile ?: return
        if (item.status != MultiStatus.DONE || item.saved) return
        // V-H2: the row Save button stays clickable until the
        // background copy sets saved=true — a second tap used to
        // start a second copy of the same file.
        if (item.saving) return
        // (audit M-V2): never save an already-optimized row — its
        // outFile IS the original, so this would write a
        // byte-identical copy named *_compressed. The row button is
        // already disabled for these; this is the safety net.
        // (v0.1.277 L-1): this check runs BEFORE item.saving is
        // set — the old order set saving=true first and returned
        // here without resetting it, so the row's Save stayed
        // dead forever after one tap on an optimized row.
        if (item.alreadyOptimized) {
            toast("Already optimized — nothing to save")
            return
        }
        item.saving = true
        multiUpdateRow(item)
        val ext = if (multiEffectiveCodec(item) == VideoCompressor.Codec.H265) "mkv" else "mp4"
        val mime = if (ext == "mkv") "video/x-matroska" else "video/mp4"
        val displayName = multiOutputName(item, ext)
        Thread {
            val saved = try {
                MediaStoreSaver.save(this, out, MediaStoreSaver.Kind.VIDEO, displayName, mime)
            } catch (_: Throwable) { null }
            runOnUiThread {
                item.saving = false
                if (saved != null) {
                    item.saved = true
                    multiUpdateRow(item)
                    multiUpdateOverall()
                    toast("Saved to Movies/Femilaa")
                } else {
                    multiUpdateRow(item)
                    toast("Couldn't save — please try again")
                }
            }
        }.start()
    }

    /** Save All: saves every DONE, unsaved video. DUPLICATE
     *  DETECTION — videos already saved individually (their own
     *  Save button) are SKIPPED, never saved twice. */
    private fun multiSaveAll() {
        // V-H2: a second tap recomputed pending before the first
        // run set saved=true — the same videos were saved twice.
        if (multiSaveAllRunning) return
        // (audit M-V2): already-optimized rows are NOT pending —
        // their outFile is the untouched original, saving it would
        // write a byte-identical *_compressed copy. Rows already
        // saving via their own Save button are also excluded, and
        // every pending row is claimed (saving=true) up front so a
        // row Save tap during Save All cannot duplicate it.
        val pending = multiSnapshot().filter { !it.removed && it.status == MultiStatus.DONE && !it.saved && !it.saving && !it.alreadyOptimized && it.outFile != null }
        if (pending.isEmpty()) {
            toast("Nothing to save yet")
            return
        }
        multiSaveAllRunning = true
        pending.forEach { it.saving = true; multiUpdateRow(it) }
        val already = multiSnapshot().count { !it.removed && it.status == MultiStatus.DONE && it.saved }
        Thread {
            var savedCount = 0
            for (item in pending) {
                try {
                    val out = item.outFile ?: continue
                    val ext = if (multiEffectiveCodec(item) == VideoCompressor.Codec.H265) "mkv" else "mp4"
                    val mime = if (ext == "mkv") "video/x-matroska" else "video/mp4"
                    val saved = try {
                        MediaStoreSaver.save(this, out, MediaStoreSaver.Kind.VIDEO, multiOutputName(item, ext), mime)
                    } catch (_: Throwable) { null }
                    if (saved != null) {
                        item.saved = true
                        savedCount++
                    }
                } finally {
                    item.saving = false
                    runOnUiThread { multiUpdateRow(item) }
                }
            }
            runOnUiThread {
                multiSaveAllRunning = false
                multiUpdateOverall()
                multiRefreshBottomBar()
                val extra = if (already > 0) " ($already already saved — skipped)" else ""
                toast("Saved $savedCount video${if (savedCount == 1) "" else "s"} to Movies/Femilaa$extra")
            }
        }.start()
    }


}
