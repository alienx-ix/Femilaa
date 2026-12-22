package com.hakunaa.app.whatsapp

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.SharedFiles
import com.hakunaa.app.image.ImageCompressor
import com.hakunaa.app.pdf.PdfTools
import com.hakunaa.app.video.ExoVideoView
import com.hakunaa.app.video.VideoCompressor
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Statistics
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.PDFRenderer
import java.io.File
import com.hakunaa.app.core.StatusBar

/**
 * WhatsApp Optimize — one tap: pick a video, photo or PDF, see its
 * details + preview, confirm, and get a copy that fits WhatsApp.
 * Targets: video ≤ 16 MB (WhatsApp's media limit — bigger videos
 * get re-compressed by WhatsApp itself), photo ≤ 200 KB at max
 * 1600 px (WhatsApp downscales photos anyway), PDF ≤ 16 MB via
 * Smart Compress. Output is never bigger than the input — if a
 * file is already within limits, it is saved as-is and shared.
 *
 * NO auto-save (v0.1.192): optimizing only shows the result with
 * a preview — the file is saved only when the user taps Save.
 * Share to WhatsApp works without saving (FileProvider).
 *
 * v0.1.271 FULL REDESIGN (pending batch, code only): PdfExport
 * professional language — light #F6F7F9 background, white
 * MaterialCardView cards (12dp corners, 1dp #D9DEE6 stroke),
 * MaterialToolbar header, pinned bottom bar (Back + primary
 * action). WhatsApp green accent kept (#128C7E). Screens:
 * Pick (three pick cards + limits card) → Detail (preview card
 * on top, file card + target chip, status / progress) → Result
 * (before/after sizes on a card, Share + Save in the bottom
 * bar, View for all three kinds — PDF in an external viewer,
 * video in the in-app player, photo fullscreen). Functional fixes in this version:
 * - H14: optimizeImage / optimizePdf threads are try/catch
 *   guarded — no more stuck "Optimizing…" on failure.
 * - H15: header Back, bottom-bar Back and system Back all run
 *   the same handleBack() (optimize guard + unsaved-result
 *   confirm); completion callbacks guard isDestroyed /
 *   isFinishing so a dead screen is never touched.
 * - H16: saveResult runs on a background thread (no UI freeze
 *   on a large video copy).
 * - M-F1: details + result previews (video frame, PDF first
 *   page, EXIF-aware photo) decode on a background thread.
 * - M-F2: the picked file keeps its SOURCE extension on the
 *   cached copy (.mov stays .mov, .png stays .png); an animated
 *   GIF is warned about (first frame only, animation lost).
 * - L-F2: the wa_img_resize_ intermediate is deleted once the
 *   result is chosen, and wa_pick_ / wa_img_resize_ no longer
 *   appear in the Cache tab (CacheManager.isCacheFile).
 * - L-F8: the fullscreen player pauses in onPause.
 *
 * Entire redesign (mockup whatsapp-entire.png): plain toolbar
 * header on every screen — no hero, no WhatsApp logo anywhere;
 * minimal Light/Dark cards, neon-lite green borders, identity
 * green #128C7E / #25D366, equal gaps, cards fill the screen.
 * Pick = Video/Photo/PDF only (no Status) + How-it-works;
 * processing = Optimizing header, flexible preview, file
 * card, progress card, ONE bottom Cancel; result = Ready
 * header, simple Ready card (no gradient) with a proper View
 * button inside it, details card, bottom ONLY flat Share to
 * WhatsApp + Save. Light+Dark via wa_* colours. Single-run
 * encode / cancel logic unchanged.
 */
class WhatsAppOptimizeActivity : AppCompatActivity() {

    companion object {
        const val VIDEO_TARGET_BYTES = 16L * 1024 * 1024
        const val IMAGE_TARGET_BYTES = 200L * 1024
        const val IMAGE_MAX_DIMENSION = 1600
        const val PDF_TARGET_BYTES = 16L * 1024 * 1024
    }

    private enum class Kind { VIDEO, IMAGE, PDF }

    /** One decoded preview: its meta line + bitmap (null = no preview). */
    private data class PreviewData(val meta: String, val bitmap: android.graphics.Bitmap?, val badge: String = "")

    private var pickedFile: File? = null
    private var pickedKind: Kind? = null
    private var pickedName: String = "file"
    /** Source extension kept on the cached copy (M-F2): ".mov"
     *  stays ".mov", ".png" stays ".png" — never forced to
     *  .mp4 / .jpg. Defaults per kind when the name has none. */
    private var pickedExt: String = "mp4"
    /** True when the picked image is an animated GIF — the
     *  optimizer keeps the first frame only (warned in UI). */
    private var pickedIsGif: Boolean = false
    private var optimizing = false
    /** Generation of the current optimize run. Cancel / a new run
     *  bumps it, so a late FFmpeg/thread callback from a cancelled
     *  run can never paint a result or re-disable buttons. */
    private var optimizeGeneration = 0
    private var cancelRequested = false
    /** FFmpeg session of the single WA video encode (cancel target). */
    @Volatile private var waVideoSessionId: Long = 0L
    /** Generation of the current pick copy (Back during reading). */
    private var pickGeneration = 0
    /** A pick copy is running on a background thread. */
    private var readingPick = false
    /** A save is running on a background thread (double-tap guard). */
    private var saving = false
    /** The themed "Result not saved yet?" confirm dialog — kept
     *  so a second Back press cannot stack a second one. */
    private var unsavedDialog: Dialog? = null
    /** Step-1 resize intermediate (optimizeImage only) — deleted
     *  as soon as the result is chosen (L-F2). */
    private var resizeIntermediate: File? = null

    // Result (not saved yet — Save is the only thing that saves).
    private var resultFile: File? = null
    private var resultKind: Kind? = null
    private var resultBefore: Long = 0
    private var resultExt: String = ""
    private var savedUri: Uri? = null
    private var savedMime: String = ""
    /** The extra note shown with the result target line (e.g. the
     *  Smart settings used) — kept so a restored result (W-M4)
     *  shows the same line it had before recreation. */
    private var resultNote: String = ""
    // v0.1.356: real codec of an as-is video result (the
    // result card used to claim H.264 for every video).
    private var resultCodecLabel: String = "H.264"
    // v0.1.364 (M9): true ONLY when the result really is a
    // WhatsApp-ready video (H.264 MP4-family, under 16 MB).
    // The single-encode-bigger fallback hands back the
    // ORIGINAL (HEVC/MKV/extra tracks…), which must never be
    // labelled "sends as-is" / "ready for WhatsApp".
    private var resultSendsAsIs: Boolean = false
    // v0.1.364 (Low): one share launch at a time — a
    // double-tap during async preparation opened two
    // choosers. Cleared when the share actually launches
    // (or fails), so returning and tapping again works.
    private var shareInFlight: Boolean = false

    // Full-screen in-app video player.
    private var fullScreenRoot: FrameLayout? = null
    private var fullScreenPlayer: ExoVideoView? = null
    private val playerHandler = Handler(Looper.getMainLooper())
    /** The file the fullscreen player is showing (picked video or
     *  result video) — saved/restored with the viewer (L-2). */
    private var fullScreenVideoFile: File? = null
    /** Restore-paused state for the fullscreen player (L-2): set
     *  just before re-opening the player after recreation, consumed
     *  once in onPrepared, cleared in closeFullScreenPlayer so a
     *  later manual play is never wrongly paused. */
    private var restoreVideoPaused = false
    private var restoreVideoPositionMs = 0
    /** Whether the player was playing when onPause paused it (L-2):
     *  onPause runs before onSaveInstanceState on recreation, so the
     *  live isPlaying() read at save time would always be false.
     *  Captured here, read at save time; only used when the viewer
     *  is open at recreation. */
    private var playerWasPlayingBeforePause = false

    // Full-screen in-app image viewer (result View for photos).
    private var fullScreenImageRoot: FrameLayout? = null
    private var fullScreenImageBitmap: android.graphics.Bitmap? = null
    private var fullScreenImageToken = 0
    /** The file the fullscreen image viewer is showing (always the
     *  result photo) — saved/restored with the viewer (L-2). */
    private var fullScreenImageFile: File? = null

    /** Video encode output (optimizeVideo only, H-10/L-8): the
     *  foreground service + in-use mark that belong to the running
     *  encode. Cleared (without unmarking) once showResult adopts
     *  the file as the result — the result's own protection then
     *  owns it. Unmarked on failure / dead screen / destroy. */
    private var encodeOutFile: File? = null
    private var encodeOutMarked = false

    // v0.1.255: two-screen flow — Pick screen vs Detail screen.
    // Picking a file goes to the Detail screen (no scrolling to
    // find the file below the pick cards).
    private var showingDetail = false

    /** Generation counters: a preview thread that finishes after
     *  a newer pick / result must not paint the old bitmap or
     *  meta over the new screen (M-F1). */
    private var detailsToken = 0
    private var resultToken = 0

    /** True while this screen can still be touched — every
     *  completion callback checks it first (H15). */
    private fun isAlive(): Boolean = !isDestroyed && !isFinishing

    /** Save bottom button (flat Share / outline Save pair):
     *  label + enabled + dimmed-when-disabled face. */
    private fun setSaveButton(label: String, enabled: Boolean) {
        findViewById<TextView>(R.id.tvSaveLabel).text = label
        findViewById<View>(R.id.btnSave).apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.55f
        }
    }

    /** File-card icon tile per kind (mockup). */
    private fun setFileIcon(kind: Kind) {
        findViewById<ImageView>(R.id.ivFileIcon).apply {
            when (kind) {
                Kind.VIDEO -> {
                    setImageResource(R.drawable.ic_video)
                    setBackgroundResource(R.drawable.bg_wa_tile_video)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.wa_icon_video))
                }
                Kind.IMAGE -> {
                    setImageResource(R.drawable.ic_image)
                    setBackgroundResource(R.drawable.bg_wa_tile_photo)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.wa_icon_photo))
                }
                Kind.PDF -> {
                    setImageResource(R.drawable.ic_pdf)
                    setBackgroundResource(R.drawable.bg_wa_tile_pdf)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.wa_icon_pdf))
                }
            }
        }
    }

    /** Bottom Back button face: neutral outlined normally,
     *  red outlined while it is the ONE processing Cancel. */
    private fun styleBackButton(cancel: Boolean) {
        (findViewById<View>(R.id.btnBack) as? MaterialButton)?.apply {
            setTextColor(getColor(if (cancel) R.color.wa_cancel else R.color.wa_text))
            strokeColor = ColorStateList.valueOf(
                getColor(if (cancel) R.color.wa_cancel else R.color.wa_card_stroke)
            )
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.wa_card))
        }
    }

    /** Pick screen: pick cards + limits + how-it-works; header
     *  back arrow closes. The fixed bottom bar hides here. */
    private fun showPickScreen() {
        showingDetail = false
        findViewById<View>(R.id.pickScroll).visibility = View.VISIBLE
        findViewById<View>(R.id.detailScroll).visibility = View.GONE
        findViewById<View>(R.id.detailBottomBar).visibility = View.GONE
        findViewById<View>(R.id.toolbar).visibility = View.VISIBLE
    }

    /** Detail screen: file card + Optimize + result; header shows
     *  a back arrow (returns to the Pick screen).
     *  v0.1.256: the fixed bottom bar (Optimize / Save) shows here. */
    private fun showDetailScreen() {
        showingDetail = true
        findViewById<View>(R.id.pickScroll).visibility = View.GONE
        findViewById<View>(R.id.detailScroll).visibility = View.VISIBLE
        findViewById<View>(R.id.detailBottomBar).visibility = View.VISIBLE
        findViewById<View>(R.id.toolbar).visibility = View.VISIBLE
    }

    private val pickVideo = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onPicked(it, Kind.VIDEO) }
    }
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onPicked(it, Kind.IMAGE) }
    }
    private val pickPdf = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onPicked(it, Kind.PDF) }
    }

    // Audit 2026-12-20: POST_NOTIFICATIONS was only ever requested
    // in Video Tools, so a user whose first encode was WhatsApp
    // Optimize never saw the "Optimizing…" notification on
    // Android 13+ (silently suppressed). Same pattern as
    // VideoToolsActivity.requestCompressNotifPermission: ask at
    // encode start, ignore the result either way — denying never
    // blocks or changes the encode, the foreground service still
    // runs, only its notification stays hidden. On grant, re-start
    // the service so the notification actually posts (the first
    // post was dropped while the dialog was up); the guards keep
    // a stale notification from outliving a finished/cancelled run.
    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && optimizing && !cancelRequested &&
                pickedKind == Kind.VIDEO
            ) {
                try {
                    WhatsAppOptimizeService.start(
                        this, "Optimizing video for WhatsApp…"
                    )
                } catch (_: Throwable) {
                }
            }
        }

    private fun requestNotifPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        try {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Throwable) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_whatsapp_optimize)
        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        // v0.1.271: MaterialToolbar header (PdfExport style).
        // Its navigation icon is dynamic — X on the Pick screen
        // (closes), back arrow on the Detail screen (returns to
        // Pick) — and it runs the SAME handleBack() as the system
        // Back key and the bottom-bar Back button (H15: the old
        // header X bypassed the optimize guard + unsaved-result
        // confirm).
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener {
            handleBack()
        }
        findViewById<View>(R.id.rowPickVideo).setOnClickListener {
            if (!optimizing && !readingPick) pickVideo.launch("video/*")
        }
        findViewById<View>(R.id.rowPickImage).setOnClickListener {
            if (!optimizing && !readingPick) pickImage.launch("image/*")
        }
        findViewById<View>(R.id.rowPickPdf).setOnClickListener {
            if (!optimizing && !readingPick) pickPdf.launch("application/pdf")
        }
        // ONE Cancel only: while processing this bottom button
        // reads "Cancel" and handleBack() cancels the run. No
        // duplicate top cancel, no Result Back button.
        findViewById<View>(R.id.btnBack).setOnClickListener { handleBack() }
        findViewById<Button>(R.id.btnOptimize).setOnClickListener { if (!optimizing) startOptimize() }
        findViewById<View>(R.id.btnSave).setOnClickListener { saveResult() }
        findViewById<View>(R.id.btnShareWa).setOnClickListener { shareToWhatsApp() }
        findViewById<View>(R.id.btnViewResult).setOnClickListener { viewResult() }
        findViewById<View>(R.id.ivPlayOverlay).setOnClickListener {
            pickedFile?.let { if (pickedKind == Kind.VIDEO) playVideo(it) }
        }
        findViewById<View>(R.id.ivPreview).setOnClickListener {
            pickedFile?.let { if (pickedKind == Kind.VIDEO) playVideo(it) }
        }
        findViewById<View>(R.id.ivResultPlayOverlay).setOnClickListener {
            resultFile?.let { if (resultKind == Kind.VIDEO) playVideo(it) }
        }
        findViewById<View>(R.id.ivResultPreview).setOnClickListener {
            resultFile?.let { if (resultKind == Kind.VIDEO) playVideo(it) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBack()
            }
        })
        // 2026-12-06 (W-M4, H1 cheap slice): restore a run that was
        // interrupted by a non-rotation recreation (font-scale /
        // locale change, multi-window resize). Rotation itself is
        // safe (portrait-locked), but those recreations used to drop
        // the user back to a fresh Pick screen mid-optimize or
        // mid-save. The picked / result files are re-adopted below;
        // a run that was still optimizing cannot resume (its thread
        // died with the old instance) and is reported as interrupted.
        savedInstanceState?.let { restoreState(it) }
        // 2026-12-06 (L-2): re-open the fullscreen player/viewer
        // after restoreState re-adopts the files it shows.
        savedInstanceState?.let { restoreViewer(it) }
    }

    /** 2026-12-06 (W-M4): persist the run across recreation — picked
     *  file + kind + name + validated extension, result file + kind
     *  + sizes + saved state, and the saving flag. The encode /
     *  save threads themselves cannot be persisted; their outcome
     *  is re-derived from the files on restore (see restoreState). */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pickedFile?.let { outState.putString("picked_path", it.absolutePath) }
        pickedKind?.let { outState.putString("picked_kind", it.name) }
        outState.putString("picked_name", pickedName)
        outState.putString("picked_ext", pickedExt)
        outState.putBoolean("picked_is_gif", pickedIsGif)
        outState.putBoolean("optimizing", optimizing)
        outState.putBoolean("reading_pick", readingPick)
        outState.putBoolean("saving", saving)
        outState.putBoolean("showing_detail", showingDetail)
        resultFile?.let { outState.putString("result_path", it.absolutePath) }
        resultKind?.let { outState.putString("result_kind", it.name) }
        outState.putLong("result_before", resultBefore)
        outState.putString("result_ext", resultExt)
        outState.putString("result_note", resultNote)
        outState.putString("result_codec", resultCodecLabel)
        outState.putBoolean("result_sends_as_is", resultSendsAsIs)
        savedUri?.let { outState.putString("saved_uri", it.toString()) }
        outState.putString("saved_mime", savedMime)
        // 2026-12-06 (L-2): fullscreen player/viewer state — which
        // file is open, and (video) whether it was playing + where.
        // Without this a recreation silently dropped the open
        // player/viewer and the video stopped. The position is read
        // here (player still exists, paused by onPause); the
        // playing flag is the one onPause captured BEFORE pausing
        // (a live read here would always be false).
        if (fullScreenRoot != null && fullScreenVideoFile != null) {
            outState.putBoolean("viewer_video", true)
            outState.putString("viewer_video_path", fullScreenVideoFile!!.absolutePath)
            outState.putBoolean("viewer_video_playing", playerWasPlayingBeforePause)
            val pos = try { fullScreenPlayer?.currentPosition ?: 0 } catch (_: Throwable) { 0 }
            outState.putInt("viewer_video_pos", pos)
        }
        if (fullScreenImageRoot != null && fullScreenImageFile != null) {
            outState.putBoolean("viewer_image", true)
            outState.putString("viewer_image_path", fullScreenImageFile!!.absolutePath)
        }
    }

    /** Re-adopt a saved run after recreation (W-M4). Files that are
     *  gone (expired / deleted while the screen was dead) are
     *  dropped and the user lands on the Pick screen, as before.
     *  A result is re-shown with its saved state; a pick without a
     *  result re-shows the detail screen with Optimize enabled. */
    private fun restoreState(state: Bundle) {
        val wasOptimizing = state.getBoolean("optimizing", false)
        val wasSaving = state.getBoolean("saving", false)
        val pickedPath = state.getString("picked_path")
        val pickedKindRestored = state.getString("picked_kind")?.let {
            try { Kind.valueOf(it) } catch (_: Throwable) { null }
        }
        val picked = pickedPath?.let { File(it) }
        if (picked == null || pickedKindRestored == null ||
            !picked.exists() || picked.length() == 0L
        ) {
            // Nothing restorable (or the pick copy was still in
            // flight when the screen died) — fresh Pick screen.
            showPickScreen()
            return
        }
        pickedFile = picked
        pickedKind = pickedKindRestored
        pickedName = state.getString("picked_name") ?: picked.name
        pickedExt = state.getString("picked_ext") ?: "mp4"
        pickedIsGif = state.getBoolean("picked_is_gif", false)
        // The new instance owns the pick now — protect it from
        // cleanExpired again (the old instance's onDestroy skips
        // its unmark on a config change, see onDestroy).
        try { CacheManager.markInUse(picked) } catch (_: Throwable) { }
        showDetails(picked, pickedKindRestored, pickedName)
        findViewById<Button>(R.id.btnOptimize).isEnabled = true
        findViewById<View>(R.id.btnBack).isEnabled = true
        showDetailScreen()
        val resultPath = state.getString("result_path")
        val resultKindRestored = state.getString("result_kind")?.let {
            try { Kind.valueOf(it) } catch (_: Throwable) { null }
        }
        val result = resultPath?.let { File(it) }
        if (result != null && resultKindRestored != null &&
            result.exists() && result.length() > 0L
        ) {
            val before = state.getLong("result_before", result.length())
            val ext = state.getString("result_ext") ?: ""
            val note = state.getString("result_note") ?: ""
            // v0.1.364 (M9): restore the honest labels too —
            // a recreated fallback result defaulted back to
            // claiming H.264 / sends-as-is.
            resultCodecLabel = state.getString("result_codec") ?: "H.264"
            resultSendsAsIs = state.getBoolean("result_sends_as_is", false)
            showResult(result, resultKindRestored, before, note, ext)
            // Re-apply the saved state showResult() resets.
            state.getString("saved_uri")?.let { uriStr ->
                val uri = try { Uri.parse(uriStr) } catch (_: Throwable) { null }
                if (uri != null) {
                    applySavedState(uri, state.getString("saved_mime") ?: "", resultKindRestored)
                }
            }
            // 2026-12-06 (W-M2): the save thread may have finished
            // its MediaStore insert+copy AFTER this state was saved
            // but BEFORE its callback set savedUri — the new
            // instance then restores with savedUri == null and Save
            // re-enabled, and tapping Save inserts a SECOND row
            // with the same display name. Only when a save was
            // actually in flight (wasSaving) look for the row it
            // must have written; a normal restore never adopts
            // here, so a legitimate first Save is never blocked by
            // an older same-named save from an earlier run.
            if (wasSaving && savedUri == null) {
                adoptSavedIfExists(result, resultKindRestored, ext)
            }
        } else if (wasOptimizing) {
            setStatus("Optimization was interrupted — tap Optimize to try again.")
        } else if (wasSaving) {
            // The save thread died with the old screen AND the
            // result file itself is gone (the if above failed) —
            // there is nothing left to save; the Save button is
            // hidden. Say the result was lost (L-1), not "Preview
            // it, then Save…" for a file that no longer exists.
            setStatus("The optimized file was lost before it could be saved — tap Optimize to try again.")
        }
    }

    /** Mark a result as saved: the saved URI + MIME plus the
     *  "Saved to …" line, disabled Save button and status — the
     *  same UI the save callback and the restore path both show,
     *  in one place so they can never disagree (W-M2). */
    private fun applySavedState(uri: Uri, mime: String, kind: Kind) {
        savedUri = uri
        savedMime = mime
        val folder = when (kind) {
            Kind.VIDEO -> "Movies/Femilaa"
            Kind.IMAGE -> "Pictures/Femilaa"
            Kind.PDF -> "Documents/Femilaa"
        }
        findViewById<TextView>(R.id.tvSaved).apply {
            text = folder
            visibility = View.VISIBLE
        }
        setSaveButton("Saved ✓", false)
        setStatus(savedStatusText(kind))
    }

    /** v0.1.364 (M9): "ready for WhatsApp" only when true. */
    private fun savedStatusText(kind: Kind): String =
        if (kind == Kind.VIDEO && !resultSendsAsIs) {
            "Saved — send it as a document on WhatsApp."
        } else {
            "Saved — ready for WhatsApp."
        }

    /** Look for a row the (dead) save thread already wrote for this
     *  result: same display name in the kind's Femilaa folder.
     *  Returns the row URI + whether it is still pending (copy in
     *  flight), or null when no such row exists / the query fails.
     *  RELATIVE_PATH needs API 29 — below that the query throws,
     *  is caught, and the caller simply leaves Save enabled,
     *  exactly as today. */
    private fun findExistingSavedUri(kind: Kind, displayName: String): Pair<Uri, Boolean>? {
        return try {
            val collection = when (kind) {
                Kind.VIDEO -> android.provider.MediaStore.Video.Media.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                )
                Kind.IMAGE -> android.provider.MediaStore.Images.Media.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                )
                Kind.PDF -> android.provider.MediaStore.Files.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                )
            }
            val folder = when (kind) {
                Kind.VIDEO -> "Movies/Femilaa/"
                Kind.IMAGE -> "Pictures/Femilaa/"
                Kind.PDF -> "Documents/Femilaa/"
            }
            contentResolver.query(
                collection,
                arrayOf(
                    android.provider.MediaStore.MediaColumns._ID,
                    android.provider.MediaStore.MediaColumns.IS_PENDING
                ),
                "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                    "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(displayName, folder),
                null
            )?.use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getLong(
                    c.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns._ID)
                )
                val pending = try {
                    c.getInt(
                        c.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.IS_PENDING)
                    )
                } catch (_: Throwable) {
                    0
                } != 0
                android.content.ContentUris.withAppendedId(collection, id) to pending
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** W-M2: adopt the row the dead save thread already wrote, so
     *  Save cannot insert a second one. Runs off the UI thread (a
     *  MediaStore query at restore time). A completed row is adopted
     *  at once; a still-pending row (copy in flight from the old
     *  thread) is re-checked once after 2s — adopted only if the
     *  copy finished, so a failed copy that deletes its row never
     *  shows a false "Saved". Guards on adopt: the screen is alive,
     *  this result is still the current one, no save is running now
     *  (the user may have tapped Save meanwhile — their in-flight
     *  save owns savedUri then), and savedUri is still unset.
     *  Anything inconclusive leaves Save enabled, as today. */
    private fun adoptSavedIfExists(result: File, kind: Kind, ext: String) {
        val displayName = displayNameFor(kind, ext)
        Thread {
            val first = findExistingSavedUri(kind, displayName)
            val completed = when {
                first == null -> null
                !first.second -> first.first
                else -> {
                    try {
                        Thread.sleep(2000)
                    } catch (_: Throwable) {
                    }
                    findExistingSavedUri(kind, displayName)
                        ?.takeIf { !it.second }?.first
                }
            } ?: return@Thread
            runOnUiThread {
                if (!isAlive()) return@runOnUiThread
                if (resultFile != result || savedUri != null || saving) return@runOnUiThread
                applySavedState(completed, mimeForExt(ext, kind), kind)
            }
        }.start()
    }

    /** L-2: re-open the fullscreen player/viewer that was open at
     *  recreation, with the file restoreState re-adopted. Video
     *  restores at its saved position; it auto-plays only if it was
     *  playing when onPause paused it (never auto-play audio the
     *  user had paused). A missing file opens nothing — the normal
     *  (no-viewer-open) restore is untouched. */
    private fun restoreViewer(state: Bundle) {
        // Only re-open a viewer for a file restoreState actually
        // adopted (picked or result) — if the pick is gone,
        // restoreState drops to the Pick screen and the result with
        // it, so a viewer for that dropped file must not reopen
        // over the Pick screen.
        if (state.getBoolean("viewer_video", false)) {
            val file = state.getString("viewer_video_path")?.let { File(it) }
            if (file != null && file.exists() && file.length() > 0L &&
                (file == pickedFile || file == resultFile)
            ) {
                restoreVideoPaused = !state.getBoolean("viewer_video_playing", false)
                restoreVideoPositionMs = state.getInt("viewer_video_pos", 0)
                playVideo(file)
            }
            return
        }
        if (state.getBoolean("viewer_image", false)) {
            val file = state.getString("viewer_image_path")?.let { File(it) }
            if (file != null && file.exists() && file.length() > 0L && file == resultFile) {
                showFullScreenImage(file)
            }
        }
    }

    /** L-8: mark the video encode output in-use once it exists, so
     *  cleanExpired cannot delete it mid-encode (its lastModified
     *  never changes while the encode runs, so it ages past the
     *  duration). Only called when the file exists — a
     *  not-yet-created output is never marked. Idempotent. */
    private fun markEncodeOutIfExists() {
        val out = encodeOutFile ?: return
        if (!encodeOutMarked && out.exists()) {
            try {
                CacheManager.markInUse(out)
            } catch (_: Throwable) {
            }
            encodeOutMarked = true
        }
    }

    /** Drop the encode output's in-use mark (failure / dead screen /
     *  destroy). Never unmarks the adopted result: callers clear
     *  the tracking without unmarking once showResult owns it. */
    private fun unmarkEncodeOut() {
        val out = encodeOutFile
        if (out != null && encodeOutMarked) {
            try {
                CacheManager.unmarkInUse(out)
            } catch (_: Throwable) {
            }
        }
        encodeOutMarked = false
        encodeOutFile = null
    }

    /** showResult adopted the encode output as the result and marked
     *  it itself — drop the encode tracking without unmarking. */
    private fun clearEncodeOutTracking() {
        encodeOutMarked = false
        encodeOutFile = null
    }

    /**
     * THE one Back path — system Back, toolbar navigation and the
     * bottom-bar Back button all come here (H15), so they can
     * never disagree again.
     * - Fullscreen player open: close it.
     * - Optimizing: stay (there is no cancel — leaving would
     *   strand the run, v0.1.260 H22).
     * - A pick copy in flight: back to Pick; the copy's
     *   completion sees showingDetail == false and drops it.
     * - Unsaved result on the Detail screen: ask first.
     * - Detail screen: back to Pick. Pick screen: exit.
     */
    private fun handleBack() {
        if (fullScreenRoot != null) {
            closeFullScreenPlayer()
            return
        }
        if (fullScreenImageRoot != null) {
            closeFullScreenImage()
            return
        }
        if (optimizing) {
            // 2026-12-11 (Alien): Back during Optimize trapped the
            // user ("can't come out") — there was NO cancel at all.
            // Back / toolbar / bottom button now CANCEL the run
            // for real (FFmpeg session cancelled, UI restored).
            cancelOptimize()
            return
        }
        if (readingPick) {
            // Cancel the pick copy: bump its generation so the
            // late copy is deleted and never adopted, and free
            // the pick cards immediately.
            pickGeneration++
            readingPick = false
            hideProgress()
            showPickScreen()
            return
        }
        if (resultFile != null && savedUri == null && showingDetail) {
            // v0.1.260 (audit H22): Back with an UNSAVED
            // result used to drop to the Pick screen and lose
            // it (Save / Share unreachable). Ask first — the
            // file stays in Cache either way.
            showUnsavedResultDialog()
            return
        }
        if (showingDetail) showPickScreen() else finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Notification Cancel action lands here (singleTop).
        if (intent.getBooleanExtra("wa_cancel", false)) cancelOptimize()
    }

    private fun isCurrentRun(gen: Int): Boolean =
        gen == optimizeGeneration && !cancelRequested

    /** Restore bottom-bar labels/state after a run ends any way. */
    private fun restoreOptimizeButtons() {
        findViewById<Button>(R.id.btnBack).apply {
            text = "Back"; isEnabled = true
        }
        styleBackButton(cancel = false)
        findViewById<Button>(R.id.btnOptimize).apply {
            visibility = View.VISIBLE
            text = "Optimize for WhatsApp"; isEnabled = true
        }
    }

    /** Real cancel (2026-12-11): kill the FFmpeg session, stop the
     *  service, delete partials, restore the UI at once. Image/PDF
     *  worker threads cannot be interrupted mid-call, so their
     *  result is discarded by the generation guard instead — the
     *  user is never trapped waiting for them. */
    private fun cancelOptimize(timeout: Boolean = false) {
        if (!optimizing) return
        cancelRequested = true
        optimizeGeneration++
        cancelWaVideoSession()
        // v0.1.356 (H8): do NOT call VideoCompressor.cancel()
        // here — it is global and killed a background Multi /
        // Single encode too. The WA encode is this screen's
        // own session (cancelWaVideoSession above); image/PDF
        // workers are discarded by the generation guard.
        try { WhatsAppOptimizeService.stop(this) } catch (_: Throwable) { }
        encodeOutFile?.let { try { it.delete() } catch (_: Throwable) { } }
        unmarkEncodeOut()
        optimizing = false
        hideProgress()
        findViewById<View>(R.id.layoutOptimizeBar).visibility = View.VISIBLE
        findViewById<View>(R.id.resultButtons).visibility = View.GONE
        restoreOptimizeButtons()
        findViewById<View>(R.id.tvStatus).visibility = View.VISIBLE
        if (timeout) {
            setStatus("Processing stopped — Android time limit reached. Tap Optimize for WhatsApp to try again.")
            toast("Processing stopped — Android time limit reached")
        } else {
            setStatus("Cancelled — tap Optimize for WhatsApp to try again.")
            toast("Optimization cancelled")
        }
    }

    /** "Result not saved yet?" confirm — themed to match this
     *  screen (WhatsApp green, rounded card, bottom-bar-style
     *  buttons), built the same programmatic-card way as
     *  PdfExport's Saved popup. The plain AlertDialog.Builder
     *  used before rendered as a default white card with BLUE
     *  text buttons that did not match the green screen behind
     *  it (user report, v0.1.272 phone test).
     *  Wording and behaviour are unchanged: Stay dismisses and
     *  keeps the result; Leave drops to the Pick screen (the
     *  file stays in Files → Cache); Back / outside tap = Stay. */
    private fun showUnsavedResultDialog() {
        if (unsavedDialog?.isShowing == true) return
        if (!isAlive()) return
        val density = resources.displayMetrics.density
        val accent = getColor(R.color.whatsapp_green_dark)
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = MaterialCardView(this).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = (1 * density).toInt().coerceAtLeast(1)
            strokeColor = com.hakunaa.app.core.AppTheme.liteBorder()
            setCardBackgroundColor(getColor(R.color.femilaa_surface))
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (20 * density).toInt()
            )
        }
        val title = TextView(this).apply {
            text = "Result not saved yet?"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.wa_text))
        }
        val message = TextView(this).apply {
            text = "Go back and lose this optimized file? It stays in Files → Cache, but you will need to optimize again to save or share it from here."
            textSize = 15f
            setTextColor(getColor(R.color.wa_text_secondary))
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        fun actionButton(text: String, filled: Boolean): MaterialButton {
            return MaterialButton(this).apply {
                this.text = text
                cornerRadius = (12 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    0, (48 * density).toInt(), 1f
                ).apply {
                    marginStart = (6 * density).toInt()
                    marginEnd = (6 * density).toInt()
                }
                if (filled) {
                    setTextColor(getColor(android.R.color.white))
                    // Deep green fill in Dark too (accent text
                    // green is bright there; white on it would
                    // wash out).
                    backgroundTintList = ColorStateList.valueOf(
                        AppTheme.pick(accent, Color.parseColor("#118477"))
                    )
                } else {
                    setTextColor(accent)
                    backgroundTintList = ColorStateList.valueOf(getColor(R.color.femilaa_surface))
                    strokeColor = ColorStateList.valueOf(accent)
                    strokeWidth = (1 * density).toInt()
                }
            }
        }
        val stayBtn = actionButton("Stay", true)
        val leaveBtn = actionButton("Leave", false)
        stayBtn.setOnClickListener { dialog.dismiss() }
        leaveBtn.setOnClickListener {
            dialog.dismiss()
            showPickScreen()
        }
        buttons.addView(stayBtn)
        buttons.addView(leaveBtn)
        inner.addView(title)
        inner.addView(message)
        inner.addView(buttons)
        card.addView(inner)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.setOnDismissListener { unsavedDialog = null }
        unsavedDialog = dialog
        try {
            dialog.show()
        } catch (_: Throwable) {
            // The popup could not be shown (e.g. the screen is
            // going away): stay on the result screen — never
            // drop a result the user did not confirm leaving.
            unsavedDialog = null
        }
    }

    override fun onPause() {
        // v0.1.271 (audit L-F8): the fullscreen player used to
        // keep playing when the user pressed Home / switched
        // apps — only onDestroy closed it. Pause here; the
        // player stays open and the user resumes with one tap.
        // 2026-12-06 (L-2): capture whether it WAS playing
        // before pausing — onSaveInstanceState runs after this
        // on recreation, so a live read there would always be
        // false and a playing video would restore paused.
        try {
            playerWasPlayingBeforePause = fullScreenPlayer?.isPlaying() == true
            if (fullScreenPlayer?.isPlaying() == true) fullScreenPlayer?.pause()
        } catch (_: Throwable) {
        }
        super.onPause()
    }

    override fun onDestroy() {
        // 2026-12-06 (H-10): the encode cannot survive its
        // activity — its completion callback targets this dead
        // instance — so a foreground service left running here
        // would be stuck with no encode behind it. Stop it on
        // EVERY destroy, including a config change (the new
        // instance reports the run interrupted and never starts
        // a service of its own). stop() is a no-op when the
        // service is not running (image/PDF runs, finished runs).
        // 2026-12-06 (L-8): same for the encode output's in-use
        // mark — the encode is dead with this instance, so the
        // mark is meaningless after destroy; unmarking here (also
        // on a config change, where the new instance never adopts
        // an in-progress encode output) cannot strip protection
        // from any file the new instance owns.
        cancelRequested = true
        optimizeGeneration++
        cancelWaVideoSession()
        // v0.1.356 (H8): do NOT call VideoCompressor.cancel()
        // here — it is global and killed a background Multi /
        // Single encode too. The WA encode is this screen's
        // own session (cancelWaVideoSession above); image/PDF
        // workers are discarded by the generation guard.
        try {
            WhatsAppOptimizeService.stop(this)
        } catch (_: Throwable) {
        }
        unmarkEncodeOut()
        // v0.1.270 (C5): drop the in-use registration — the
        // activity is going away, so the picked file is no longer
        // a live job's input and normal cache expiry applies again.
        // 2026-12-06 (W-M4/W-M7): on a configuration change the
        // OLD instance is destroyed AFTER the new one is created
        // and has already re-marked the files — unmarking here
        // would strip the new instance's protection. Skip the
        // unmark when the destroy is for a config change (the new
        // instance re-marks in onCreate / showResult); unmark on
        // a real finish, as before. The result file (W-M7) is
        // unmarked here too, unless it is the picked file itself
        // (an as-is result) — the pick's own unmark covers it.
        if (!isChangingConfigurations) {
            pickedFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
            resultFile?.let {
                if (it != pickedFile) {
                    try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { }
                }
            }
            resizeIntermediate?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
        }
        // v0.1.271 (L-F2): a resize intermediate is never a
        // result — drop it with the screen instead of leaving
        // it for cache expiry.
        dropResizeIntermediate()
        closeFullScreenPlayer()
        closeFullScreenImage()
        unsavedDialog?.dismiss()
        super.onDestroy()
    }

    /**
     * Source extension for the cached pick copy (M-F2): the
     * display name's extension when it is a known container for
     * this kind, else the content MIME subtype, else the kind
     * default. A ".mov" stays ".mov" (its display name and its
     * stored MIME stay true) and a ".png" stays ".png" — the
     * old code forced every video to ".mp4" and every image to
     * ".jpg". Unknown / missing extensions fall back safely.
     */
    private fun sourceExtension(uri: Uri, displayName: String, kind: Kind): String {
        val allowed = when (kind) {
            Kind.VIDEO -> setOf(
                "mp4", "mov", "mkv", "webm", "avi", "3gp", "m4v",
                "ts", "flv", "wmv", "mpg"
            )
            Kind.IMAGE -> setOf(
                "jpg", "jpeg", "png", "webp", "gif", "bmp",
                "tif", "tiff", "avif", "heic"
            )
            Kind.PDF -> setOf("pdf")
        }
        val fromName = displayName.substringAfterLast('.', "")
            .lowercase().trim()
        if (fromName in allowed) return fromName
        val mimeSubtype = try {
            contentResolver.getType(uri)?.substringAfter('/', "")?.lowercase()?.trim()
        } catch (_: Throwable) {
            null
        }
        val mapped = when (mimeSubtype) {
            "jpeg" -> "jpg"
            "quicktime" -> "mov"
            "x-matroska" -> "mkv"
            "x-ms-wmv" -> "wmv"
            else -> mimeSubtype
        }
        if (mapped != null && mapped in allowed) return mapped
        return when (kind) {
            Kind.VIDEO -> "mp4"
            Kind.IMAGE -> "jpg"
            Kind.PDF -> "pdf"
        }
    }

    private fun onPicked(uri: Uri, kind: Kind) {
        if (optimizing || readingPick) return
        val name = FileUtils.fileName(contentResolver, uri)
        val ext = sourceExtension(uri, name, kind)
        readingPick = true
        val pickGen = ++pickGeneration
        // Show the Detail screen at once with a "Reading file…"
        // state — the copy itself runs on a background thread,
        // so a large video no longer freezes the picker (M-F1
        // pattern: no heavy work on the UI thread).
        showDetailScreen()
        findViewById<TextView>(R.id.tvFileName).text = name
        setFileIcon(kind)
        findViewById<TextView>(R.id.tvDetails).text = "Reading file…"
        findViewById<TextView>(R.id.tvFileSize).text = ""
        findViewById<View>(R.id.tvPreviewBadge).visibility = View.GONE
        findViewById<View>(R.id.tvGifWarning).visibility = View.GONE
        findViewById<View>(R.id.cardDetails).visibility = View.GONE
        findViewById<View>(R.id.resultInfo).visibility = View.GONE
        findViewById<View>(R.id.cardResultDetails).visibility = View.GONE
        // v0.1.272: a previous result hides the target chip + the
        // status line (no-scroll result screen) — a new pick
        // restores both before the details load.
        findViewById<View>(R.id.tvTarget).visibility = View.VISIBLE
        findViewById<View>(R.id.tvStatus).visibility = View.VISIBLE
        findViewById<View>(R.id.resultButtons).visibility = View.GONE
        findViewById<View>(R.id.layoutOptimizeBar).visibility = View.VISIBLE
        restoreOptimizeButtons()
        findViewById<Button>(R.id.btnOptimize).isEnabled = false
        findViewById<View>(R.id.btnBack).isEnabled = true
        findViewById<View>(R.id.layoutProgress).visibility = View.VISIBLE
        findViewById<ProgressBar>(R.id.progressBar).isIndeterminate = true
        findViewById<TextView>(R.id.tvProgressText).text = "Reading file…"
        findViewById<TextView>(R.id.tvProgressPercent).text = ""
        findViewById<TextView>(R.id.tvProgressMeta).text = "Your file stays on this phone."
        findViewById<View>(R.id.cardProcessingInfo).visibility = View.GONE
        setStatus("Reading file…")
        Thread {
            var pickStorageFull = false
            val file = try {
                FileUtils.copyUriToCache(this, uri, "wa_pick_${System.currentTimeMillis()}.$ext") {
                    pickStorageFull = true
                }
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (pickGen != pickGeneration) {
                    // Back cancelled this pick copy — drop it.
                    file?.let { try { it.delete() } catch (_: Throwable) { } }
                    return@runOnUiThread
                }
                readingPick = false
                // 2026-12-06: the old code checked isAlive() FIRST
                // and returned before the !showingDetail branch that
                // deletes the orphan copy — a wa_pick_ file was left
                // until cache expiry whenever the screen died during
                // the copy. Delete the orphan before either return:
                // a dead screen adopts nothing, and neither does a
                // screen the user already backed out of.
                if (!isAlive() || !showingDetail) {
                    file?.let { try { it.delete() } catch (_: Throwable) { } }
                    return@runOnUiThread
                }
                findViewById<View>(R.id.btnBack).isEnabled = true
                if (file == null || !file.exists() || file.length() == 0L) {
                    // v0.1.260 (audit M-W8): copyUriToCache returns
                    // the File even when the source could not be
                    // read (openInputStream() null) — a phantom
                    // 0-byte pick would otherwise be "optimized"
                    // and "saved". Abort here, before any state
                    // is set, if the copy does not exist or is empty.
                    // 2026-12-06: FileUtils.copyUriToCache now returns
                    // null on a null stream / 0 bytes copied — that
                    // null is caught by this same check (file == null).
                    file?.let { try { it.delete() } catch (_: Throwable) { } }
                    hideProgress()
                    // v0.1.364 (M12): storage-full copy failure
                    // is not an unreadable file.
                    toast(
                        if (pickStorageFull) {
                            "Not enough storage — free some space and try again"
                        } else {
                            "Couldn't read that file"
                        }
                    )
                    showPickScreen()
                    return@runOnUiThread
                }
                // v0.1.270 (C5): register the picked file in-use so
                // cleanExpired cannot delete it while an optimize is
                // running or waiting (its lastModified never changes
                // while the job runs, so it ages past the duration) —
                // and drop the previous pick's registration. Unregistered
                // again in onDestroy.
                val oldPicked = pickedFile
                if (oldPicked != null && oldPicked != file) {
                    try { CacheManager.unmarkInUse(oldPicked) } catch (_: Throwable) { }
                }
                // A previous pick's resize intermediate is stale now.
                dropResizeIntermediate()
                pickedFile = file
                if (file.exists()) CacheManager.markInUse(file)
                pickedKind = kind
                pickedName = name
                pickedExt = ext
                // M-F2: an animated GIF picked via image/* is
                // reduced to a static first frame by the image
                // engine (JPEG/WebP stills) — warn in the UI
                // instead of silently dropping the animation.
                pickedIsGif = (kind == Kind.IMAGE && ext == "gif")
                if (pickedIsGif) toast("Animated GIF — only the first frame is kept")
                // 2026-12-06 (W-M7): the previous result is replaced
                // by this pick — drop its in-use protection (unless
                // it is the previous pick itself, an as-is result,
                // which the pick unmark above already covers).
                val oldResult = resultFile
                if (oldResult != null && oldResult != oldPicked && oldResult != file) {
                    try { CacheManager.unmarkInUse(oldResult) } catch (_: Throwable) { }
                }
                resultFile = null
                resultKind = null
                resultNote = ""
                resultSendsAsIs = false
                savedUri = null
                savedMime = ""
                saving = false
                hideProgress()
                showDetails(file, kind, name)
                findViewById<Button>(R.id.btnOptimize).isEnabled = true
                setStatus("Ready — tap Optimize for WhatsApp to start.")
                // v0.1.255: go to the Detail (next) screen — the file no
                // longer appears below the pick cards by scrolling.
                showDetailScreen()
            }
        }.start()
    }

    /** Recycle the bitmap a preview ImageView currently holds
     *  (if any) before it is replaced or cleared — v0.1.260
     *  (audit L-W2): the old previews were dropped with
     *  setImageBitmap(null) and never recycled, leaking one full
     *  preview bitmap per pick / result. */
    private fun recyclePreviewBitmap(view: ImageView) {
        val old = (view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (old != null && !old.isRecycled) {
            try { old.recycle() } catch (_: Throwable) { }
        }
        view.setImageBitmap(null)
    }

    /**
     * Picked-file details + preview. The meta text (size) and the
     * target chip appear at once; the heavy work — video frame
     * grab, PDF first-page render, EXIF-aware photo decode —
     * runs on a background thread (M-F1: it used to run on the
     * UI thread, freezing the app on a large PDF / long video).
     * A stale thread (newer pick since) recycles its bitmap and
     * paints nothing. Previews still recycle correctly.
     */
    private fun showDetails(file: File, kind: Kind, name: String) {
        val token = ++detailsToken
        findViewById<TextView>(R.id.tvFileName).text = name
        setFileIcon(kind)
        findViewById<View>(R.id.tvGifWarning).visibility =
            if (kind == Kind.IMAGE && pickedIsGif) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tvFileSize).text = FileUtils.formatSize(file.length())
        findViewById<TextView>(R.id.tvDetails).text = ""
        findViewById<View>(R.id.tvPreviewBadge).visibility = View.GONE
        findViewById<TextView>(R.id.tvTarget).text = when (kind) {
            Kind.VIDEO -> "Target: under 16 MB, H.264"
            Kind.IMAGE -> "Target: under 200 KB, 1600 px"
            Kind.PDF -> "Target: under 16 MB, Smart Compress"
        }
        val preview = findViewById<ImageView>(R.id.ivPreview)
        val playOverlay = findViewById<ImageView>(R.id.ivPlayOverlay)
        recyclePreviewBitmap(preview)
        preview.visibility = View.GONE
        playOverlay.visibility = View.GONE
        // v0.1.256: the preview card now holds BOTH the picked file
        // and the result — hide the result side so only the picked
        // file shows here.
        findViewById<ImageView>(R.id.ivResultPreview).visibility = View.GONE
        findViewById<ImageView>(R.id.ivResultPlayOverlay).visibility = View.GONE
        findViewById<MaterialCardView>(R.id.cardDetails).visibility = View.VISIBLE
        Thread {
            val data: PreviewData? = try {
                when (kind) {
                    Kind.VIDEO -> {
                        val retriever = MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(file.absolutePath)
                            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: "?"
                            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: "?"
                            val meta = StringBuilder(FileUtils.formatSize(file.length()))
                            if (durMs > 0) meta.append(" • ${formatDuration(durMs)}")
                            meta.append(" • ${w}×$h")
                            val bmp = retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            PreviewData(meta.toString(), bmp, if (durMs > 0) formatDuration(durMs) else "")
                        } finally {
                            try { retriever.release() } catch (_: Throwable) { }
                        }
                    }
                    Kind.IMAGE -> {
                        // v0.1.260 (audit M-W5): the preview used raw
                        // BitmapFactory.decodeFile, which ignores EXIF —
                        // a portrait phone photo showed sideways / as a
                        // thin band. decodeBitmapWithExif (cap 800px, the
                        // same preview size as before, H10 pattern) shows
                        // it upright. The details line keeps the ORIGINAL
                        // dimensions, swapped when the EXIF rotation is
                        // 90°/270° (the displayed width/height swap).
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, bounds)
                        val swapped = FileUtils.exifRotationDegrees(file.absolutePath) == 90f ||
                            FileUtils.exifRotationDegrees(file.absolutePath) == 270f
                        val w = if (swapped) bounds.outHeight else bounds.outWidth
                        val h = if (swapped) bounds.outWidth else bounds.outHeight
                        val meta = "${FileUtils.formatSize(file.length())} • ${w}×${h} px"
                        PreviewData(meta, FileUtils.decodeBitmapWithExif(file.absolutePath, 800))
                    }
                    Kind.PDF -> {
                        // v0.1.260 (audit L-W1): the document was loaded
                        // TWICE — once for the page count, once for the
                        // first-page render. One load now serves both;
                        // the single .use still closes it correctly.
                        PDDocument.load(file).use { doc ->
                            val pages = doc.numberOfPages
                            val meta = if (pages > 0) {
                                "${FileUtils.formatSize(file.length())} • $pages pages"
                            } else {
                                FileUtils.formatSize(file.length())
                            }
                            val bmp = if (pages > 0) {
                                PDFRenderer(doc).renderImageWithDPI(0, 72f)
                            } else {
                                null
                            }
                            PreviewData(meta, bmp)
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (!isAlive() || token != detailsToken) {
                    // Stale or dead — recycle the bitmap instead
                    // of painting it over the newer screen.
                    data?.bitmap?.let {
                        try { if (!it.isRecycled) it.recycle() } catch (_: Throwable) { }
                    }
                    return@runOnUiThread
                }
                if (data == null) return@runOnUiThread
                // File card (mockup): meta top-right, size
                // bottom-right — split the combined meta line.
                val parts = data.meta.split(" • ")
                findViewById<TextView>(R.id.tvFileSize).text = parts.firstOrNull() ?: ""
                findViewById<TextView>(R.id.tvDetails).text =
                    parts.drop(1).joinToString(" · ")
                findViewById<TextView>(R.id.tvPreviewBadge).apply {
                    text = data.badge
                    visibility = if (data.badge.isNotBlank()) View.VISIBLE else View.GONE
                }
                data.bitmap?.let {
                    preview.setImageBitmap(it)
                    preview.visibility = View.VISIBLE
                    if (kind == Kind.VIDEO) playOverlay.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun startOptimize() {
        val file = pickedFile ?: return
        val kind = pickedKind ?: return
        if (readingPick || optimizing) return
        optimizing = true
        cancelRequested = false
        val gen = ++optimizeGeneration
        // ONE Cancel only (Style 1 correction): Optimize hides,
        // the bottom Back button becomes the single full-width
        // red Cancel. No duplicate cancel in the progress area.
        findViewById<Button>(R.id.btnOptimize).visibility = View.GONE
        findViewById<Button>(R.id.btnBack).apply {
            isEnabled = true; text = "Cancel"
        }
        styleBackButton(cancel = true)
        findViewById<View>(R.id.layoutOptimizeBar).visibility = View.VISIBLE
        findViewById<View>(R.id.resultButtons).visibility = View.GONE
        findViewById<View>(R.id.resultInfo).visibility = View.GONE
        findViewById<View>(R.id.cardResultDetails).visibility = View.GONE
        findViewById<View>(R.id.tvTarget).visibility = View.GONE
        findViewById<View>(R.id.tvStatus).visibility = View.GONE
        findViewById<View>(R.id.layoutProgress).visibility = View.VISIBLE
        val progress = findViewById<ProgressBar>(R.id.progressBar)
        progress.isIndeterminate = true
        progress.progress = 0
        findViewById<TextView>(R.id.tvProgressText).text = "Optimizing…"
        findViewById<TextView>(R.id.tvProgressPercent).text = ""
        findViewById<TextView>(R.id.tvProgressMeta).text =
            "Your file stays on this phone."
        findViewById<TextView>(R.id.tvProcTarget).text = when (kind) {
            Kind.VIDEO -> "Under 16 MB · H.264"
            Kind.IMAGE -> "200 KB · 1600 px"
            Kind.PDF -> "Under 16 MB · Document"
        }
        findViewById<TextView>(R.id.tvProcOutput).text = when (kind) {
            Kind.VIDEO -> "~14 MB · one pass"
            Kind.IMAGE -> "One pass · JPG/WebP"
            Kind.PDF -> "One pass · PDF"
        }
        findViewById<TextView>(R.id.tvProcThirdLabel).text = when (kind) {
            Kind.VIDEO -> "Audio"
            Kind.IMAGE -> "Quality"
            Kind.PDF -> "Quality"
        }
        findViewById<TextView>(R.id.tvProcThird).text = when (kind) {
            Kind.VIDEO -> "Kept · clear"
            Kind.IMAGE -> "Sharp & fast"
            Kind.PDF -> "Full quality"
        }
        findViewById<View>(R.id.cardProcessingInfo).visibility = View.VISIBLE
        setStatus("Optimizing… tap Cancel anytime to stop.")
        when (kind) {
            Kind.VIDEO -> optimizeVideo(file, gen)
            Kind.IMAGE -> optimizeImage(file, gen)
            Kind.PDF -> optimizePdf(file, gen)
        }
    }

    private fun hideProgress() {
        findViewById<View>(R.id.layoutProgress).visibility = View.GONE
    }

    private fun updateProgress(p: Int, label: String = "Optimizing…") {
        if (!isAlive()) return
        val progress = findViewById<ProgressBar>(R.id.progressBar)
        progress.isIndeterminate = false
        progress.progress = p.coerceIn(0, 100)
        findViewById<TextView>(R.id.tvProgressText).text = label
        findViewById<TextView>(R.id.tvProgressPercent).text = "${p.coerceIn(0, 100)}%"
    }

    /** Kill the single WA video FFmpeg session, if one is running. */
    private fun cancelWaVideoSession() {
        val id = waVideoSessionId
        if (id != 0L) {
            try { FFmpegKit.cancel(id) } catch (_: Throwable) { }
        }
    }

    /**
     * WhatsApp video — SINGLE attempt only (Alien, 2026-12-11:
     * "16 MB varala na, varatha kotu" — if it does not reach
     * 16 MB, give whatever comes). No retry ladder, no looping
     * progress: ONE encode whose video bitrate is calculated
     * from the duration to aim at <=16 MB, then that result is
     * shown as-is, honestly labelled if still over 16 MB.
     * - Already <=16 MB in a WhatsApp container (mp4/m4v/mov):
     *   ready as-is instantly, ZERO encodes.
     * - Otherwise one WA-owned FFmpeg encode (VideoCompressor
     *   untouched): budget = 96% of 16 MB (container/VBV margin;
     *   for a fits-but-wrong-container file, 98% of its own size
     *   so the result is never bigger), total bitrate =
     *   budget*8/duration, split audio/video, resolution capped
     *   to what the bitrate can carry. -b:v/-maxrate/-bufsize
     *   (1 s VBV) keeps the size close to the calculation.
     * - Duration unknown: still ONE encode (CRF 33, 720p cap).
     * - Result bigger than the input is never handed back
     *   (never-bigger law): the original is shown instead.
     * - Probe + encode start on a background thread (no UI
     *   freeze); Cancel kills this session from every place.
     */
    private fun optimizeVideo(file: File, gen: Int) {
        val inputSize = file.length()
        // v0.1.356: storage check before any work.
        try {
            val free = cacheDir.usableSpace
            // v0.1.358 (M9): free==0 must fail early too.
            if (free < 32L * 1024 * 1024) {
                optimizeFailed("Not enough storage — free some space and try again.")
                return
            }
        } catch (_: Throwable) {
        }
        if (inputSize <= VIDEO_TARGET_BYTES &&
            pickedExt.lowercase() in setOf("mp4", "m4v", "mov")
        ) {
            // v0.1.356: size+container alone do not make it
            // WhatsApp-ready — an HEVC/AV1 mp4 under 16 MB
            // was labelled "ready as-is · H.264". Probe the
            // codec (bg thread); only H.264 (+AAC/no audio)
            // is ready as-is, anything else gets the single
            // encode below at its own size budget.
            Thread {
                var codec = ""
                var audioCodec = ""
                var videoCount = 0
                var audioCount = 0
                var extraCount = 0
                var isHdr = false
                var pixFmt = ""
                try {
                    val info = FFprobeKit.getMediaInformation(file.absolutePath)
                    for (stream in info.mediaInformation?.streams ?: emptyList()) {
                        val t = (stream.type ?: "").lowercase()
                        when (t) {
                            "video" -> {
                                videoCount++
                                if (codec.isEmpty()) {
                                    codec = (stream.codec ?: "").lowercase()
                                    try {
                                        pixFmt = (stream.getStringProperty(
                                            "pix_fmt"
                                        ) ?: "").lowercase()
                                        val trc = stream.getStringProperty(
                                            "color_transfer"
                                        ) ?: ""
                                        if (trc.contains("smpte2084", true) ||
                                            trc.contains("arib-std-b67", true)
                                        ) isHdr = true
                                    } catch (_: Throwable) { }
                                }
                            }
                            "audio" -> {
                                audioCount++
                                if (audioCodec.isEmpty()) {
                                    audioCodec = (stream.codec ?: "").lowercase()
                                }
                            }
                            // Subtitle / data / attachment tracks:
                            // not WhatsApp-ready as-is.
                            else -> extraCount++
                        }
                    }
                } catch (_: Throwable) {
                }
                // v0.1.356: ready-as-is only for exactly one
                // SDR 8-bit yuv420p H.264 video + at most one
                // AAC audio and no extra tracks. HEVC/AV1,
                // HDR, 10-bit/4:2:2 and multi-track files get
                // the single encode (which drops extras and
                // notes it) instead of a false "ready".
                val waReady = codec == "h264" &&
                    videoCount == 1 && audioCount <= 1 &&
                    extraCount == 0 && !isHdr &&
                    (pixFmt.isEmpty() || pixFmt == "yuv420p" ||
                        pixFmt == "yuvj420p") &&
                    (audioCodec.isEmpty() || audioCodec == "aac")
                runOnUiThread {
                    if (!isCurrentRun(gen) || !isAlive()) return@runOnUiThread
                    if (waReady) {
                        resultCodecLabel = "H.264"
                        resultSendsAsIs = true
                        finishWithOriginal(
                            file, Kind.VIDEO,
                            "Already under 16 MB — ready for WhatsApp as-is."
                        )
                    } else {
                        startWaEncode(file, gen)
                    }
                }
            }.start()
            return
        }
        startWaEncode(file, gen)
    }

    private fun startWaEncode(file: File, gen: Int) {
        val inputSize = file.length()
        val out = File(cacheDir, "femilaa_wa_video_${System.currentTimeMillis()}.mp4")
        encodeOutFile = out
        markEncodeOutIfExists()
        // Audit 2026-12-20: ask for POST_NOTIFICATIONS here (the
        // only WhatsApp flow with a notification) — no-op once
        // granted or on Android < 13, deny = encode continues
        // without the notification, never blocked.
        requestNotifPermission()
        // v0.1.350: foreground-service timeout -> same safe
        // cancel as the notification Cancel (session killed,
        // partial deleted, UI restored), with a time-limit
        // message. Never retries — single encode preserved.
        WhatsAppOptimizeService.timeoutHandler = {
            runOnUiThread { cancelOptimize(timeout = true) }
        }
        try {
            WhatsAppOptimizeService.start(this, "Optimizing video for WhatsApp…")
        } catch (_: Throwable) {
        }
        // Background thread: FFprobe is synchronous — on the UI
        // thread it froze every button ("buttons not working").
        Thread { runWaSingleEncode(file, out, inputSize, gen) }.start()
    }

    /** The one and only WA video encode. Runs on a bg thread. */
    private fun runWaSingleEncode(file: File, out: File, inputSize: Long, gen: Int) {
        if (!isCurrentRun(gen)) return
        // Probe duration + audio presence (bg thread).
        var durationSec = 0.0
        var hasAudio = true
        var audioCount = 0
        var subtitleCount = 0
        var isHdr = false
        // v0.1.364 (M9): source codec facts, so the
        // encode-bigger fallback can label the ORIGINAL
        // honestly instead of claiming H.264 / ready.
        var videoCodec = ""
        var audioCodec = ""
        var videoCount = 0
        var extraCount = 0
        var pixFmt = ""
        try {
            val info = FFprobeKit.getMediaInformation(file.absolutePath)
            durationSec = info.mediaInformation?.duration?.toDoubleOrNull() ?: 0.0
            val streams = info.mediaInformation?.streams ?: emptyList()
            hasAudio = streams.any { stream ->
                stream.type?.equals("audio", ignoreCase = true) == true
            }
            audioCount = streams.count {
                it.type?.equals("audio", ignoreCase = true) == true
            }
            subtitleCount = streams.count {
                it.type?.equals("subtitle", ignoreCase = true) == true
            }
            for (stream in streams) {
                when ((stream.type ?: "").lowercase()) {
                    "video" -> {
                        videoCount++
                        if (videoCodec.isEmpty()) {
                            videoCodec = (stream.codec ?: "").lowercase()
                            try {
                                pixFmt = (stream.getStringProperty("pix_fmt")
                                    ?: "").lowercase()
                            } catch (_: Throwable) { }
                        }
                    }
                    "audio" -> if (audioCodec.isEmpty()) {
                        audioCodec = (stream.codec ?: "").lowercase()
                    }
                    else -> extraCount++
                }
            }
            for (stream in streams) {
                if (stream.type?.equals("video", ignoreCase = true) == true) {
                    try {
                        val trc = stream.getStringProperty("color_transfer") ?: ""
                        if (trc.contains("smpte2084", true) ||
                            trc.contains("arib-std-b67", true)
                        ) isHdr = true
                    } catch (_: Throwable) { }
                }
            }
        } catch (_: Throwable) {
        }
        if (durationSec <= 0.0) {
            try {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    durationSec = (retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L) / 1000.0
                } finally {
                    try { retriever.release() } catch (_: Throwable) { }
                }
            } catch (_: Throwable) {
            }
        }
        if (!isCurrentRun(gen)) return

        // Bitrate calculation: aim at 96% of 16 MB in one pass.
        var budgetBytes = VIDEO_TARGET_BYTES * 96 / 100
        if (inputSize <= VIDEO_TARGET_BYTES) {
            // Fits but wrong container: aim just under its own
            // size so the single encode is never bigger.
            budgetBytes = minOf(budgetBytes, inputSize * 98 / 100)
        }
        val useBitrate = durationSec > 0.5
        var audioBps = 128_000L
        var videoBps = 0L
        var maxHeight = 720
        if (useBitrate) {
            val totalBps = (budgetBytes * 8.0 / durationSec).toLong()
            audioBps = when {
                totalBps >= 512_000L -> 128_000L
                totalBps >= 256_000L -> 96_000L
                totalBps >= 128_000L -> 64_000L
                else -> 32_000L
            }
            // Floor: extremely long videos cannot fit 16 MB at any
            // watchable bitrate — encode at the floor and label
            // the over-16 MB result honestly, no second attempt.
            videoBps = (totalBps - audioBps).coerceIn(40_000L, 12_000_000L)
            maxHeight = when {
                videoBps >= 1_800_000L -> 1080
                videoBps >= 900_000L -> 720
                videoBps >= 450_000L -> 540
                videoBps >= 250_000L -> 480
                videoBps >= 120_000L -> 360
                else -> 240
            }
        }

        val args = mutableListOf<String>()
        args += "-y"
        args += "-i"; args += file.absolutePath
        // Strip source metadata (title / location / dates) and
        // chapters. Rotation is baked in by FFmpeg autorotate on
        // decode, so no rotation tag is needed in the output.
        args += "-map_metadata"; args += "-1"
        args += "-map_chapters"; args += "-1"
        // First video stream + audio if present (optional map:
        // a silent video encodes fine instead of failing).
        args += "-map"; args += "0:v:0"
        // v0.1.356: FIRST audio track only — "0:a?" mapped
        // every audio track, each at the full audio bitrate,
        // so multi-audio files blew past 16 MB. Extra tracks
        // are noted honestly on the result.
        args += "-map"; args += "0:a:0?"
        args += "-c:v"; args += "libx264"
        if (useBitrate) {
            args += "-b:v"; args += videoBps.toString()
            args += "-maxrate"; args += videoBps.toString()
            args += "-bufsize"; args += videoBps.toString()
        } else {
            args += "-crf"; args += "33"
        }
        args += "-pix_fmt"; args += "yuv420p"
        // Cap the SHORT side to what the bitrate carries
        // (never upscale, always even for yuv420p).
        // v0.1.356 (H5): height-only cap made 720p portrait
        // 405x720; now portrait caps width (720x1280) and
        // landscape is unchanged.
        args += "-vf"
        args += "scale=w='if(gt(iw\\,ih)\\,-2\\,trunc(min($maxHeight\\,iw)/2)*2)':" +
            "h='if(gt(iw\\,ih)\\,trunc(min($maxHeight\\,ih)/2)*2\\,-2)'"
        if (hasAudio) {
            args += "-c:a"; args += "aac"
            args += "-b:a"; args += audioBps.toString()
        }
        args += "-movflags"; args += "+faststart"
        args += out.absolutePath

        val durationMs = (durationSec * 1000).toLong()
        var finished = false
        try {
            val session = com.arthenica.ffmpegkit.FFmpegSession.create(
                args.toTypedArray()
            ) { s ->
                finished = true
                VideoCompressor.unregisterProgress(s.sessionId)
                // Cancelled/stale run: clean partial, touch nothing.
                if (!isCurrentRun(gen)) {
                    try { out.delete() } catch (_: Throwable) { }
                    return@create
                }
                val ok = ReturnCode.isSuccess(s.returnCode)
                val size = if (out.exists()) out.length() else 0L
                runOnUiThread {
                    try { WhatsAppOptimizeService.stop(this) } catch (_: Throwable) { }
                    if (!isCurrentRun(gen) || !isAlive()) {
                        try { out.delete() } catch (_: Throwable) { }
                        return@runOnUiThread
                    }
                    when {
                        ok && size in 1 until inputSize -> {
                            // Whatever size came out is the result —
                            // labelled honestly if still over 16 MB.
                            var note = if (size > VIDEO_TARGET_BYTES)
                                "Send it as a document." else ""
                            if (isHdr) {
                                note = (note + " HDR video: colours may look lighter.").trim()
                            }
                            if (audioCount > 1 || subtitleCount > 0) {
                                note = (note + " Extra audio/subtitle tracks not kept.").trim()
                            }
                            resultCodecLabel = "H.264"
                            resultSendsAsIs = size <= VIDEO_TARGET_BYTES
                            showResult(out, Kind.VIDEO, inputSize, note, "mp4")
                            clearEncodeOutTracking()
                        }
                        ok && size <= 0L -> {
                            // v0.1.356: success code but empty
                            // output (storage full) — a failure,
                            // not "already as small as it gets".
                            try { out.delete() } catch (_: Throwable) { }
                            unmarkEncodeOut()
                            optimizeFailed(
                                "Not enough storage — free some space and try again."
                            )
                        }
                        ok -> {
                            // Never bigger than the input: hand the
                            // original back, honestly labelled.
                            // v0.1.364 (M9): the original may be
                            // HEVC/MKV/extra-track — it is NOT
                            // H.264 and does NOT send as-is just
                            // because the encode came out bigger.
                            // Single encode unchanged; only the
                            // label/message tell the truth now.
                            try { out.delete() } catch (_: Throwable) { }
                            unmarkEncodeOut()
                            val originalWaReady = videoCodec == "h264" &&
                                videoCount == 1 && audioCount <= 1 &&
                                extraCount == 0 && !isHdr &&
                                (pixFmt.isEmpty() || pixFmt == "yuv420p" ||
                                    pixFmt == "yuvj420p") &&
                                (audioCodec.isEmpty() || audioCodec == "aac") &&
                                pickedExt.lowercase() in
                                    setOf("mp4", "m4v", "mov")
                            resultCodecLabel = when (videoCodec) {
                                "h264" -> "H.264"
                                "hevc" -> "HEVC"
                                "av1" -> "AV1"
                                "" -> "Original format"
                                else -> videoCodec.uppercase()
                            }
                            resultSendsAsIs = originalWaReady &&
                                inputSize <= VIDEO_TARGET_BYTES
                            finishWithOriginal(
                                file, Kind.VIDEO,
                                when {
                                    resultSendsAsIs ->
                                        "Already as small as it gets — ready as-is."
                                    inputSize > VIDEO_TARGET_BYTES ->
                                        "Couldn't get under 16 MB in one attempt — original kept, send as a document."
                                    else ->
                                        "Couldn't make a smaller WhatsApp-ready copy in one attempt — original kept. It may not send as a WhatsApp video; send as a document."
                                }
                            )
                        }
                        else -> {
                            try { out.delete() } catch (_: Throwable) { }
                            optimizeFailed("Couldn't optimize this video. Try another file.")
                        }
                    }
                }
            }
            waVideoSessionId = session.sessionId
            // v0.1.356: shared sessionId-routed progress — a
            // background Multi/Single encode can neither steal
            // this progress nor feed its % into this screen.
            VideoCompressor.registerProgress(session.sessionId) { statistics ->
                if (finished || !isCurrentRun(gen)) return@registerProgress
                val time = statistics.time
                if (durationMs > 0 && time > 0) {
                    val percent = ((time.toDouble() / durationMs.toDouble()) * 100.0)
                        .toInt().coerceIn(0, 100)
                    runOnUiThread {
                        if (isCurrentRun(gen)) {
                            updateProgress(percent, "Optimizing…")
                            WhatsAppOptimizeService.updateProgress(percent)
                            markEncodeOutIfExists()
                        }
                    }
                }
            }
            FFmpegKitConfig.asyncFFmpegExecute(session)
            // Cancel raced in before the id was stored: kill now.
            if (!isCurrentRun(gen)) cancelWaVideoSession()
        } catch (t: Throwable) {
            runOnUiThread {
                if (!isCurrentRun(gen) || !isAlive()) return@runOnUiThread
                try { out.delete() } catch (_: Throwable) { }
                optimizeFailed("Couldn't optimize this video. Try another file.")
            }
        }
    }

    private fun optimizeImage(file: File, gen: Int) {
        Thread {
            // v0.1.271 (audit H14): this thread used to have NO
            // try/catch — any failure (decode crash, disk full)
            // left "Optimizing…" stuck forever with `optimizing`
            // still true. Any failure now reaches optimizeFailed,
            // which resets the flag and restores the Optimize button.
            try {
                val inputSize = file.length()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                // No "already under the limit" skip: even a photo that
                // already fits gets best-compressed with quality kept.
                // Step 1: resize to max 1600 px if needed (no visible loss
                // on phone screens).
                var working = file
                val largest = maxOf(bounds.outWidth, bounds.outHeight)
                if (largest > IMAGE_MAX_DIMENSION) {
                    val resized = File(cacheDir, "wa_img_resize_${System.currentTimeMillis()}.jpg")
                    if (ImageCompressor.resize(file, resized, IMAGE_MAX_DIMENSION)) {
                        working = resized
                        resizeIntermediate = resized
                        // 2026-12-06 (W-M7): the intermediate is a live
                        // job file while the run uses it — protect it
                        // from cleanExpired like the pick (unmarked +
                        // deleted by dropResizeIntermediate).
                        if (resized.exists()) CacheManager.markInUse(resized)
                    }
                }
                // Step 2: best quality first — try JPEG/WebP 85/70/60 and
                // keep the smallest. If it fits the target, that is the
                // best result: smallest file at the highest quality.
                val best = ImageCompressor.compressBest(working, File(cacheDir, "femilaa_wa_img_best_${System.currentTimeMillis()}"))
                if (best != null && best.first.length() in 1..IMAGE_TARGET_BYTES) {
                    val (bestFile, format, note) = best
                    runOnUiThread {
                        // 2026-12-06: dead screen — delete the orphan
                        // output instead of leaving it until expiry.
                        if (!isAlive() || !isCurrentRun(gen)) {
                            try { bestFile.delete() } catch (_: Throwable) { }
                            return@runOnUiThread
                        }
                        showResult(bestFile, Kind.IMAGE, inputSize, note, format.extension)
                    }
                    return@Thread
                }
                // Step 3: still over target — binary-search the JPEG
                // quality to hit it.
                val out = File(cacheDir, "femilaa_wa_img_${System.currentTimeMillis()}.jpg")
                val targetResult = ImageCompressor.compressToTargetSize(working, out, IMAGE_TARGET_BYTES)
                runOnUiThread {
                    // 2026-12-06: dead screen — delete every orphan
                    // candidate (target output + best) instead of
                    // leaving them until cache expiry.
                    if (!isAlive() || !isCurrentRun(gen)) {
                        try { targetResult?.delete() } catch (_: Throwable) { }
                        try { out.delete() } catch (_: Throwable) { }
                        try { best?.first?.delete() } catch (_: Throwable) { }
                        return@runOnUiThread
                    }
                    val targetOk = targetResult != null && targetResult.exists() &&
                        targetResult.length() in 1 until inputSize
                    when {
                        targetOk -> {
                            best?.first?.let { try { it.delete() } catch (_: Throwable) { } }
                            showResult(targetResult!!, Kind.IMAGE, inputSize, "", "jpg")
                        }
                        best != null -> {
                            // Smallest possible, still over target — keep it anyway.
                            try { out.delete() } catch (_: Throwable) { }
                            val (bestFile, format, note) = best
                            showResult(bestFile, Kind.IMAGE, inputSize, "$note (still over 200 KB, smallest possible)", format.extension)
                        }
                        else -> {
                            try { out.delete() } catch (_: Throwable) { }
                            finishWithOriginal(file, Kind.IMAGE, "Already as small as it gets — ready as-is.")
                        }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    optimizeFailed("Couldn't optimize: ${t.message ?: "unknown error"}")
                }
            }
        }.start()
    }

    private fun optimizePdf(file: File, gen: Int) {
        Thread {
            // v0.1.271 (audit H14): same missing try/catch as
            // optimizeImage — a Smart Compress failure used to
            // strand the screen on "Optimizing…" forever.
            try {
                val inputSize = file.length()
                val out = File(cacheDir, "femilaa_wa_pdf_${System.currentTimeMillis()}.pdf")
                // 2026-12-06 (P-M3): the old code ignored the return
                // value — a FAILED MOVE (a smaller result existed but
                // could not be moved to [out]) fell into the else
                // branch and was reported as "Already as small as it
                // gets". compressSmartBest signals "already" as
                // (0, "already") when nothing could shrink the file;
                // any other result with no output at [out] is a
                // failed move, not an already-small file — including
                // the PDF worker's new failure signal: compressSmartBest
                // returns null when the best result could not be moved
                // to [out], which the Elvis below turns into a
                // (0, "move-failed") pair so the else branch reports
                // it as a real failure, not "already small".
                val (replaced, smartNote) = PdfTools.compressSmartBest(file, out) ?: (0 to "move-failed")
                runOnUiThread {
                    // 2026-12-06: dead screen — delete the orphan
                    // output instead of leaving it until expiry.
                    if (!isAlive() || !isCurrentRun(gen)) {
                        try { out.delete() } catch (_: Throwable) { }
                        return@runOnUiThread
                    }
                    if (out.exists() && out.length() < inputSize) {
                        val extra = if (out.length() > PDF_TARGET_BYTES) " Still over 16 MB — WhatsApp will send it as a document." else ""
                        showResult(out, Kind.PDF, inputSize, extra, "pdf")
                    } else if (replaced == 0 && smartNote == "already") {
                        // Already the smallest it can be — save the original as-is.
                        try { out.delete() } catch (_: Throwable) { }
                        finishWithOriginal(file, Kind.PDF, "Already as small as it gets — ready as-is.")
                    } else {
                        // A smaller result existed but could not be
                        // saved to the output path — a real failure,
                        // not an already-small file.
                        try { out.delete() } catch (_: Throwable) { }
                        optimizeFailed("Couldn't save the optimized PDF")
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isAlive()) return@runOnUiThread
                    optimizeFailed("Couldn't optimize: ${t.message ?: "unknown error"}")
                }
            }
        }.start()
    }

    /** Delete the step-1 resize intermediate, if one exists.
     *  It is never the result and never the picked file — once
     *  the result is chosen (or the pick is replaced, or the
     *  run fails, or the screen dies) it is garbage (L-F2). */
    private fun dropResizeIntermediate() {
        val f = resizeIntermediate
        resizeIntermediate = null
        if (f != null && f != resultFile && f != pickedFile) {
            // 2026-12-06 (W-M7): drop its in-use protection too.
            try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
            try { f.delete() } catch (_: Throwable) { }
        }
    }

    /** The file is already within WhatsApp's limits — show it as-is. */
    private fun finishWithOriginal(file: File, kind: Kind, message: String) {
        if (!isAlive()) return
        // v0.1.260 (audit M-W8): never publish a phantom pick —
        // if the file is missing or 0 bytes, stop here instead of
        // showing (and letting the user save) an empty file.
        if (!file.exists() || file.length() == 0L) {
            optimizing = false
            hideProgress()
            restoreOptimizeButtons()
            findViewById<View>(R.id.tvStatus).visibility = View.VISIBLE
            setStatus("Couldn't optimize — the file couldn't be read.")
            toast("Couldn't read that file")
            return
        }
        // The as-is result keeps the SOURCE extension (M-F2): a
        // .mov video is shared/saved as .mov, a .png as .png.
        // 2026-12-06 (W-M3): use pickedExt — the VALIDATED
        // extension from sourceExtension() — not the raw filename
        // extension. A file named "photo.png.backup" (or with no /
        // unknown extension) used to be saved/shared as ".backup"
        // with a fallback MIME; pickedExt is always a real
        // extension for the kind.
        val ext = pickedExt.ifBlank {
            when (kind) {
                Kind.VIDEO -> "mp4"
                Kind.IMAGE -> "jpg"
                Kind.PDF -> "pdf"
            }
        }
        dropResizeIntermediate()
        showResult(file, kind, file.length(), message, ext)
    }

    /**
     * Show the result — preview + sizes — WITHOUT saving. The file
     * is saved only when the user taps Save. The output is never
     * bigger than the input — callers check that before reaching here.
     */
    private fun showResult(out: File, kind: Kind, before: Long, note: String, ext: String) {
        if (!isAlive()) return
        optimizing = false
        hideProgress()
        dropResizeIntermediate()
        // 2026-12-06 (W-M7): the previous result (if any) is
        // replaced — drop its protection, unless it is the picked
        // file itself (an as-is result). Then protect THIS result:
        // it was never marked, so cleanExpired could delete an
        // unsaved result whose encode ran past the 5-min default
        // (e.g. after a process kill + relaunch's start clean).
        val prevResult = resultFile
        if (prevResult != null && prevResult != out && prevResult != pickedFile) {
            try { CacheManager.unmarkInUse(prevResult) } catch (_: Throwable) { }
        }
        resultFile = out
        if (out.exists()) CacheManager.markInUse(out)
        resultKind = kind
        resultBefore = before
        resultExt = ext
        resultNote = note
        savedUri = null
        savedMime = ""
        saving = false
        val after = out.length()
        findViewById<TextView>(R.id.tvResultSizes).text = if (after < before) {
            "${FileUtils.formatSize(before)}  >  ${FileUtils.formatSize(after)}"
        } else {
            FileUtils.formatSize(after)
        }
        findViewById<TextView>(R.id.tvResultSmaller).apply {
            text = if (after < before) FileUtils.savedPercent(before, after) else ""
            visibility = if (after < before) View.VISIBLE else View.GONE
        }
        if (kind != Kind.VIDEO) {
            findViewById<View>(R.id.tvPreviewBadge).visibility = View.GONE
        }
        val targetText = when (kind) {
            // v0.1.364 (M9): under 16 MB is not "ready" when
            // the format itself is not WhatsApp-ready.
            Kind.VIDEO -> when {
                after > VIDEO_TARGET_BYTES ->
                    "Still over 16 MB — send as a document."
                resultSendsAsIs -> "Under 16 MB"
                else -> "Under 16 MB, but not a WhatsApp-ready format."
            }
            Kind.IMAGE -> if (after <= IMAGE_TARGET_BYTES) "Under 200 KB" else "Still over 200 KB — smallest possible."
            Kind.PDF -> if (after <= PDF_TARGET_BYTES) "Under 16 MB" else "Still over 16 MB — WhatsApp will send it as a document."
        }
        findViewById<TextView>(R.id.tvResultTarget).text =
            if (note.isNotBlank()) "$targetText $note" else targetText
        findViewById<TextView>(R.id.tvResultFileName).text = pickedName
        findViewById<TextView>(R.id.tvResultFormat).text = when (kind) {
            Kind.VIDEO -> "${ext.uppercase()} · $resultCodecLabel"
            Kind.IMAGE -> ext.uppercase()
            Kind.PDF -> "PDF · Document"
        }
        findViewById<TextView>(R.id.tvResultQuality).text = when (kind) {
            Kind.VIDEO -> when {
                resultSendsAsIs -> "Full — sends as-is"
                after > VIDEO_TARGET_BYTES -> "Send as a document"
                else -> "May not send as a WhatsApp video"
            }
            Kind.IMAGE -> "Sharp & fast"
            Kind.PDF -> "Full quality"
        }
        findViewById<TextView>(R.id.tvSaved).text = "Cache · tap Save to keep"
        findViewById<View>(R.id.cardResultDetails).visibility = View.VISIBLE
        setSaveButton("Save", true)
        // v0.1.271: the bottom bar swaps Optimize -> Share + Save
        // (no Done — v0.1.272 removed it; the toolbar back arrow
        // is the way out). Back stays available on the toolbar.
        findViewById<View>(R.id.layoutOptimizeBar).visibility = View.GONE
        findViewById<View>(R.id.resultButtons).visibility = View.VISIBLE
        restoreOptimizeButtons()
        // v0.1.256 redesign: the preview card now shows the RESULT
        // (hide the picked-file preview), the result info shows in
        // the CENTER, and the bottom bar swaps Optimize -> Share +
        // Save.
        findViewById<ImageView>(R.id.ivPreview).visibility = View.GONE
        findViewById<ImageView>(R.id.ivPlayOverlay).visibility = View.GONE
        // View for ALL three kinds: a proper white button INSIDE
        // the Ready card (not a plain text link) — PDF opens in an external
        // viewer, video plays in-app, photo opens fullscreen.
        // (Before this it was PDF-only; image/video results had
        // no View button at all — user report, v0.1.272 test.)
        findViewById<MaterialButton>(R.id.btnViewResult).apply {
            visibility = View.VISIBLE
            if (kind == Kind.VIDEO) setIconResource(R.drawable.ic_wa_play) else icon = null
            text = when (kind) {
                Kind.PDF -> "View PDF"
                Kind.VIDEO -> "View video"
                Kind.IMAGE -> "View photo"
            }
        }
        showResultPreview(out, kind)
        findViewById<View>(R.id.resultInfo).visibility = View.VISIBLE
        // v0.1.272: no-scroll result screen — the target chip and
        // the status line are redundant here (the result card
        // carries the target line; the Save button + "Saved to …"
        // line carry the state), so hide them and let the result
        // card sit above the fold. Restored on the next pick.
        findViewById<View>(R.id.tvTarget).visibility = View.GONE
        findViewById<View>(R.id.tvStatus).visibility = View.GONE
        setStatus("Preview it, then Save or Share to WhatsApp.")
    }

    /**
     * Preview of the OPTIMIZED file on the result card. Decodes
     * on a background thread (M-F1: video frame grab + PDF
     * first-page render used to run on the UI thread). A stale
     * thread recycles its bitmap and paints nothing.
     */
    private fun showResultPreview(file: File, kind: Kind) {
        val token = ++resultToken
        val preview = findViewById<ImageView>(R.id.ivResultPreview)
        val playOverlay = findViewById<ImageView>(R.id.ivResultPlayOverlay)
        recyclePreviewBitmap(preview)
        preview.visibility = View.GONE
        playOverlay.visibility = View.GONE
        Thread {
            val bitmap: android.graphics.Bitmap? = try {
                when (kind) {
                    Kind.VIDEO -> {
                        val retriever = MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(file.absolutePath)
                            retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } finally {
                            try { retriever.release() } catch (_: Throwable) { }
                        }
                    }
                    Kind.IMAGE -> {
                        // v0.1.260 (audit M-W5): EXIF-aware preview, same
                        // as showDetails — raw decodeFile showed portrait
                        // photos sideways here too.
                        FileUtils.decodeBitmapWithExif(file.absolutePath, 800)
                    }
                    Kind.PDF -> {
                        PDDocument.load(file).use { doc ->
                            if (doc.numberOfPages > 0) {
                                PDFRenderer(doc).renderImageWithDPI(0, 72f)
                            } else {
                                null
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (!isAlive() || token != resultToken) {
                    bitmap?.let {
                        try { if (!it.isRecycled) it.recycle() } catch (_: Throwable) { }
                    }
                    return@runOnUiThread
                }
                bitmap?.let {
                    preview.setImageBitmap(it)
                    preview.visibility = View.VISIBLE
                    if (kind == Kind.VIDEO) playOverlay.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    /** Save the result to shared storage — the ONLY thing that saves.
     *  v0.1.271 (audit H16): MediaStoreSaver.save copies the whole
     *  file — on the MAIN thread a large video froze the UI. It
     *  now runs on a background thread (PdfExportActivity.saveChosen
     *  pattern); the Save button shows "Saving…" and cannot be
     *  double-tapped while the copy runs. */
    private fun saveResult() {
        if (saving || optimizing) return
        val out = resultFile ?: return
        val kind = resultKind ?: return
        saving = true
        setSaveButton("Saving…", false)
        setStatus("Saving…")
        Thread {
            val displayName = displayNameFor(kind, resultExt)
            val folderKind = when (kind) {
                Kind.VIDEO -> MediaStoreSaver.Kind.VIDEO
                Kind.IMAGE -> MediaStoreSaver.Kind.IMAGE
                Kind.PDF -> MediaStoreSaver.Kind.DOCUMENT
            }
            val mime = mimeForExt(resultExt, kind)
            val folder = when (kind) {
                Kind.VIDEO -> "Movies/Femilaa"
                Kind.IMAGE -> "Pictures/Femilaa"
                Kind.PDF -> "Documents/Femilaa"
            }
            val uri = try {
                // 2026-12-06 (L-5): pass the explicit MIME — save()
                // already takes a mimeOverride, but this call never
                // passed it, so the stored MIME relied on MimeTypeMap
                // alone and fell back to the kind default for any
                // extension it doesn't know (.flv/.heic/.avif/.opus).
                MediaStoreSaver.save(this, out, folderKind, displayName, mime)
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                saving = false
                if (!isAlive()) return@runOnUiThread
                if (uri == null) {
                    toast("Couldn't save the file")
                    setSaveButton("Save", true)
                    setStatus("Preview it, then Save or Share to WhatsApp.")
                    return@runOnUiThread
                }
                savedUri = uri
                savedMime = mime
                // 2026-12-06 (W-M7): the result is saved in shared
                // storage now — the cache copy no longer needs
                // protection from cleanExpired. (Not when the result
                // IS the picked file: the pick stays protected while
                // this screen holds it.)
                if (out != pickedFile) {
                    try { CacheManager.unmarkInUse(out) } catch (_: Throwable) { }
                }
                findViewById<TextView>(R.id.tvSaved).apply {
                    text = folder
                    visibility = View.VISIBLE
                }
                setSaveButton("Saved ✓", false)
                setStatus(savedStatusText(kind))
            }
        }.start()
    }

    /** View the optimized result (the result card's View button
     *  — same place and pill style for all three kinds).
     *  PDF opens in an external viewer (PdfExport View-button
     *  pattern — the app has no built-in PDF reader); video
     *  plays in the in-app fullscreen player; photo opens in
     *  the in-app fullscreen image viewer. Always the RESULT
     *  file, never the original input. View never changes the
     *  result and never saves. */
    private fun viewResult() {
        if (optimizing) return
        val out = resultFile ?: return
        // 2026-12-06: a 0-byte result used to open the player and
        // only then error — check the length up front too.
        if (!out.exists() || out.length() == 0L) {
            toast("Couldn't open this file")
            return
        }
        when (resultKind) {
            Kind.PDF -> {
                // v0.1.363: background share preparation.
                SharedFiles.uriForAsync(this, out) { uri ->
                    if (!isAlive()) return@uriForAsync
                    // v0.1.364 (Low): preparation failure (e.g.
                    // legacy-storage copy) is NOT "no app" —
                    // only a real ActivityNotFound says that.
                    if (uri == null) {
                        toast("Couldn't open this file")
                        return@uriForAsync
                    }
                    try {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/pdf")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        toast("No app can open PDF files")
                    } catch (_: Throwable) {
                        toast("Couldn't open this file")
                    }
                }
            }
            Kind.VIDEO -> playVideo(out)
            Kind.IMAGE -> showFullScreenImage(out)
            null -> return
        }
    }

    /** Full-screen view of the optimized PHOTO (result View
     *  button). A plain black overlay like the video player —
     *  no zoom, tap anywhere, X, or Back to close. Decodes
     *  EXIF-aware on a background thread (the result is at
     *  most 1600 px, so a 1600 cap shows it full quality); a
     *  stale decode recycles its bitmap and paints nothing. */
    private fun showFullScreenImage(file: File) {
        if (!isAlive()) return
        closeFullScreenPlayer()
        closeFullScreenImage()
        // 2026-12-06 (L-2): remember which file the viewer shows,
        // so recreation can re-open it.
        fullScreenImageFile = file
        val token = ++fullScreenImageToken
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(image)
        val close = TextView(this).apply {
            text = "✕"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // Below the status bar, easy to tap (like the
                // VideoTools fullscreen player).
                topMargin = statusBarHeightPx()
            }
        }
        root.addView(close)
        root.setOnClickListener { closeFullScreenImage() }
        close.setOnClickListener { closeFullScreenImage() }
        (findViewById<View>(android.R.id.content) as ViewGroup).addView(root)
        fullScreenImageRoot = root
        Thread {
            val bitmap = try {
                FileUtils.decodeBitmapWithExif(file.absolutePath, 1600)
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (!isAlive() || token != fullScreenImageToken || fullScreenImageRoot !== root) {
                    bitmap?.let { try { if (!it.isRecycled) it.recycle() } catch (_: Throwable) { } }
                    return@runOnUiThread
                }
                if (bitmap == null) {
                    toast("Couldn't open this image")
                    closeFullScreenImage()
                    return@runOnUiThread
                }
                fullScreenImageBitmap = bitmap
                image.setImageBitmap(bitmap)
            }
        }.start()
    }

    private fun closeFullScreenImage() {
        val root = fullScreenImageRoot ?: return
        // Invalidate any decode still running for this viewer.
        fullScreenImageToken++
        fullScreenImageRoot = null
        fullScreenImageFile = null
        try {
            (findViewById<View>(android.R.id.content) as ViewGroup).removeView(root)
        } catch (_: Throwable) {
        }
        fullScreenImageBitmap?.let {
            try { if (!it.isRecycled) it.recycle() } catch (_: Throwable) { }
        }
        fullScreenImageBitmap = null
    }

    /** Real MIME for an extension — MimeTypeMap first, kind
     *  default as fallback. The old code hardcoded "image/jpeg"
     *  for anything that was not mp4/webp/png/pdf, so an as-is
     *  .mov was shared as image/jpeg. MediaStoreSaver.save
     *  already derives the stored MIME from the extension; this
     *  keeps the SHARE mime true too.
     *  2026-12-06 (W-M3): explicit map for extensions MimeTypeMap
     *  may not know (Android-version dependent) — without it .flv
     *  fell back to video/mp4 and .heic/.avif to image/jpeg. */
    private fun mimeForExt(ext: String, kind: Kind): String {
        val explicit = when (ext.lowercase()) {
            "flv" -> "video/x-flv"
            "heic" -> "image/heic"
            "avif" -> "image/avif"
            "opus" -> "audio/opus"
            else -> null
        }
        if (explicit != null) return explicit
        val fromMap = try {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())
        } catch (_: Throwable) {
            null
        }
        if (!fromMap.isNullOrBlank()) return fromMap
        return when (kind) {
            Kind.VIDEO -> "video/mp4"
            Kind.IMAGE -> "image/jpeg"
            Kind.PDF -> "application/pdf"
        }
    }

    /** Share to WhatsApp directly — works WITHOUT saving first. */
    private fun shareToWhatsApp() {
        if (optimizing) return
        // v0.1.364 (Low): single-chooser guard — a double-tap
        // while preparation runs (or the chooser is opening)
        // must not launch a second share.
        if (shareInFlight) return
        val out = resultFile ?: return
        val kind = resultKind ?: return
        shareInFlight = true
        if (savedUri != null) {
            launchWhatsAppShare(savedUri!!, savedMime)
        } else {
            // v0.1.363: background share preparation — a large
            // result copy can no longer freeze this screen.
            val mime = mimeForExt(resultExt, kind)
            val accepted = SharedFiles.uriForAsync(this, out) { uri ->
                shareInFlight = false
                if (!isAlive()) return@uriForAsync
                if (uri == null) toast("Couldn't share this file")
                else launchWhatsAppShare(uri, mime)
            }
            // Dropped as a duplicate preparation: the first
            // request's callback owns the launch.
            if (!accepted) shareInFlight = false
        }
    }

    private fun launchWhatsAppShare(uri: Uri, mime: String) {
        // Guard held across the actual launch; released in
        // finally so a later tap (after returning) works.
        shareInFlight = true
        try {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            setPackage("com.whatsapp")
        }
        try {
            startActivity(share)
        } catch (_: Throwable) {
            // WhatsApp not installed — fall back to the generic chooser.
            val fallback = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(Intent.createChooser(fallback, "Share via"))
            } catch (_: ActivityNotFoundException) {
                toast("No app can share this file")
            } catch (_: Throwable) {
                toast("Couldn't share this file")
            }
        }
        } finally {
            shareInFlight = false
        }
    }

    /** In-app full-screen video player (ExoPlayer, same as Video Tools). */
    private fun playVideo(file: File) {
        closeFullScreenPlayer()
        closeFullScreenImage()
        // 2026-12-06 (L-2): remember which file the player shows,
        // so recreation can re-open it. (Not cleared by the closes
        // above: restoreViewer sets the restore flags before calling
        // here, and closeFullScreenPlayer must not touch them.)
        fullScreenVideoFile = file
        val uri = Uri.fromFile(file)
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
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(4), dp(16), dp(4))
        }
        val time = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 14f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottomRow.addView(playPause)
        bottomRow.addView(time)
        controls.addView(seek)
        controls.addView(bottomRow)
        root.addView(controls)
        val close = TextView(this).apply {
            text = "✕"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // Below the status bar, easy to tap (like the
                // VideoTools fullscreen player).
                topMargin = statusBarHeightPx()
            }
        }
        root.addView(close)
        var userSeeking = false
        val tick = object : Runnable {
            override fun run() {
                val p = fullScreenPlayer ?: return
                if (p !== player) return
                if (p.duration > 0) {
                    if (!userSeeking) {
                        seek.progress = ((p.currentPosition.toLong() * 1000) / p.duration).toInt()
                    }
                    time.text = "${formatClock(p.currentPosition.toLong())} / ${formatClock(p.duration)}"
                    playPause.text = if (p.isPlaying()) "❚❚" else "▶"
                }
                // v0.1.260 (audit L-W10): keep re-posting even
                // while the duration is still 0 (not ready yet) —
                // the old code only re-posted when duration > 0,
                // so a video whose duration wasn't ready left the
                // time stuck at "00:00 / 00:00". The tick stops
                // when the player is closed (closeFullScreenPlayer
                // removes the callbacks).
                playerHandler.postDelayed(this, 500)
            }
        }
        player.onPrepared = {
            // 2026-12-06: guard the dead screen — starting the
            // player and posting the tick on a destroyed activity
            // used to touch dead views (all other completion
            // callbacks already guard with isAlive()).
            if (isAlive()) {
                // 2026-12-06 (L-2): a restored player resumes
                // paused at its saved position when it was paused
                // at recreation — never auto-play audio the user
                // had paused. The flag is consumed here, so a later
                // manual play is never wrongly paused.
                if (restoreVideoPaused) {
                    restoreVideoPaused = false
                    try {
                        player.seekTo(restoreVideoPositionMs)
                    } catch (_: Throwable) {
                    }
                } else {
                    player.start()
                }
                playerHandler.post(tick)
            } else {
                restoreVideoPaused = false
            }
        }
        player.onError = {
            // 2026-12-06 (L-2): onPrepared never fires after an
            // error, so a pending restore flag would otherwise
            // leak into the next manual play and pause it.
            restoreVideoPaused = false
            // 2026-12-06: same guard — a Toast on a destroyed
            // activity was the residual risk here.
            if (isAlive()) {
                toast("Couldn't play this video")
                closeFullScreenPlayer()
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && player.duration > 0) {
                    player.seekTo((progress.toLong() * player.duration / 1000).toInt())
                }
            }
            override fun onStartTrackingTouch(s: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar?) { userSeeking = false }
        })
        playPause.setOnClickListener {
            if (player.isPlaying()) player.pause() else player.start()
        }
        root.setOnClickListener {
            if (player.isPlaying()) player.pause() else player.start()
        }
        close.setOnClickListener { closeFullScreenPlayer() }
        (findViewById<View>(android.R.id.content) as ViewGroup).addView(root)
        fullScreenRoot = root
        fullScreenPlayer = player
        player.setVideoURI(uri)
    }

    private fun closeFullScreenPlayer() {
        val root = fullScreenRoot ?: return
        playerHandler.removeCallbacksAndMessages(null)
        try {
            fullScreenPlayer?.stopPlayback()
        } catch (_: Throwable) {
        }
        fullScreenPlayer = null
        // 2026-12-06 (L-2): the player shows no file now. (The
        // restore flags are deliberately NOT cleared here:
        // restoreViewer sets them before calling playVideo, and
        // playVideo closes any previous player first — clearing
        // them here would drop the pending restore. They are
        // consumed in onPrepared / cleared in onError instead.)
        fullScreenVideoFile = null
        try {
            (findViewById<View>(android.R.id.content) as ViewGroup).removeView(root)
        } catch (_: Throwable) {
        }
        fullScreenRoot = null
    }

    private fun optimizeFailed(message: String) {
        // 2026-12-06 (H-10/L-8): a failed run ends here — stop the
        // foreground service and drop the encode output's in-use
        // mark FIRST, before the isAlive guard: a dead screen's
        // failure must still release both (a return above them
        // would strand a running service + a permanently-marked
        // file). Both are no-ops when never started (image/PDF
        // runs, or a service start that threw). optimizeFailed is
        // the one failure exit for all three kinds, so every
        // failure path funnels here.
        try {
            WhatsAppOptimizeService.stop(this)
        } catch (_: Throwable) {
        }
        unmarkEncodeOut()
        if (!isAlive()) return
        optimizing = false
        hideProgress()
        dropResizeIntermediate()
        findViewById<View>(R.id.layoutOptimizeBar).visibility = View.VISIBLE
        findViewById<View>(R.id.resultButtons).visibility = View.GONE
        restoreOptimizeButtons()
        findViewById<View>(R.id.tvStatus).visibility = View.VISIBLE
        setStatus(message)
    }

    private fun displayNameFor(kind: Kind, ext: String): String {
        val base = pickedName.substringBeforeLast('.', pickedName).ifBlank { "file" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "${base}_whatsapp.$ext"
    }

    private fun setStatus(text: String) {
        findViewById<TextView>(R.id.tvStatus).text = text
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000).toInt()
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    private fun formatClock(ms: Long): String {
        val totalSeconds = (ms / 1000).toInt()
        return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }
}
