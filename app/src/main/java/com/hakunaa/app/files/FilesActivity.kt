package com.hakunaa.app.files

import android.content.ContentUris
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.SharedFiles
import com.hakunaa.app.MainActivity
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.scanner.ScannerActivity
import com.hakunaa.app.ui.EXTRA_MAIN_TAB
import com.hakunaa.app.ui.MainNavTab
import com.hakunaa.app.ui.buildMainBottomNav
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Files section (v0.1.250, user 2026-12-03).
 *
 * v0.1.251 (2026-12-03, user phone test): Search bar REMOVED (user:
 * "Top Search Button vendam"); header moved up flush below the status
 * bar ("X and Files Heading inu Top la perfect place la varanum");
 * category chips now horizontally scrollable (the "PDFs" chip wrapped
 * to two lines on a 360dp screen in v0.1.250); chip order is now
 * All, PDF, Video, Image, Audio (user: "Flow All, PDF, Video, Image,
 * Audio.. Ipdi varanum"), singular labels.
 * File rows (v0.1.251, user phone test 16:22 IST): NO play circle and
 * NO View button — left is a small SQUARE thumbnail (real video frame
 * / image via loadThumbnail, coloured type square for audio / PDF),
 * right end is a 3-dot menu (⋮) with Open, Share, Download, Save As.
 * Download saves a copy to Download/Femilaa; Save As opens the
 * system picker (user picks where + what name).
 *
 * Home → Files. Design A — Google Files style (user picked A "with
 * More lot of improvement", 2026-12-03 11:25 IST). Professional,
 * inspired by Google Files / Samsung My Files:
 * - Storage card: device storage used + cache size + progress bar.
 * - Segmented tabs: Files | Cache (grey container, Steel-blue selected).
 * - Files tab: category chips All / PDF / Video / Image / Audio +
 *   clean rows with a coloured type icon, name, size • date, View.
 * - Cache tab: auto-clear timer chips (5min / 10min / 1hr / 2hr /
 *   5hr / 12hr / 24hr, default 5min) + rows with View + Restore.
 *   Expired files are deleted when this screen opens and on app
 *   start (CacheManager.cleanExpired), so unwanted cache never piles up.
 * - Accent: steel blue #3E5C76 (2026-12-11: purple was poor in Dark; steel reads professional in Light + Dark).
 * - Saved files get CLEAN names (cleanSaveName in VideoToolsActivity):
 *   original name + "_compressed", never the femilaa_* temp name.
 *
 * This screen touches ONLY the Files section — no other tool, screen
 * or setting is changed here.
 */
class FilesActivity : AppCompatActivity() {

    // Theme-aware at creation (Light = exact original, Dark =
    // sampled equivalent): getters, so every use below — page,
    // storage card, tab track, selected tab/chip, bar fill,
    // timer tile, video type tile — picks the current theme.
    private val purple: Int get() = AppTheme.pick(0xFF3E5C76.toInt(), 0xFF5B82A6.toInt())
    private val purpleLight: Int get() = AppTheme.pick(0xFFE8EEF3.toInt(), 0xFF1C2836.toInt())
    private val pageBg: Int get() = AppTheme.page(0xFFF8F9FA.toInt())
    // Files colour visibility (2026-12-11, user: still not
    // correct/visible in Dark after the steel-blue change).
    // Explicit light/dark pairs with a clear step between every
    // layer — page -> card/track container -> track -> fill —
    // instead of mapped colours that landed almost on top of
    // each other. Light keeps the exact steel identity; Dark
    // gets a brighter steel fill and a light-steel selected
    // pill with dark text (white on the old #5B82A6 was weak).
    private val storageCardStroke: Int
        get() = AppTheme.pick(0xFFC9D6E2.toInt(), 0xFF3D546E.toInt())
    private val storageTrack: Int
        get() = AppTheme.pick(0xFFC7D5E3.toInt(), 0xFF3A4F66.toInt())
    private val storageFill: Int
        get() = AppTheme.pick(0xFF3E5C76.toInt(), 0xFF93BDDD.toInt())
    private val selectedBg: Int
        get() = AppTheme.pick(0xFF3E5C76.toInt(), 0xFF7CA6C9.toInt())
    private val selectedFg: Int
        get() = AppTheme.pick(Color.WHITE, 0xFF0E1E2E.toInt())
    private val selectedStroke: Int
        get() = AppTheme.pick(0xFF3E5C76.toInt(), 0xFFA9C8E2.toInt())
    private val chipGrey: Int
        get() = AppTheme.pick(0xFFF1F3F4.toInt(), 0xFF1E2833.toInt())
    private val tabTrackStroke: Int
        get() = AppTheme.pick(0xFFD9DEE6.toInt(), 0xFF33465C.toInt())
    private val chipFace: Int
        get() = AppTheme.pick(Color.WHITE, 0xFF1E2833.toInt())
    private val chipStroke: Int
        get() = AppTheme.pick(0xFFCFD8DC.toInt(), 0xFF5A7189.toInt())

    private lateinit var tabContainer: LinearLayout
    private lateinit var tabFiles: TextView
    private lateinit var tabCache: TextView
    private lateinit var storageText: TextView
    private lateinit var storageBarFill: View
    private lateinit var filesScroll: ScrollView
    private lateinit var cacheScroll: ScrollView
    private lateinit var filesBox: LinearLayout
    private lateinit var cacheBox: LinearLayout
    private lateinit var chipRow: LinearLayout
    private lateinit var cacheListBox: LinearLayout
    private lateinit var cacheInfo: TextView
    private lateinit var contentBox: LinearLayout
    private lateinit var timerCard: LinearLayout
    private lateinit var cacheEmpty: TextView

    private var showingCache = false
    private var filesFilter = "All"
    private var savedFiles: List<SavedFile> = emptyList()
    private var cacheFiles: List<CacheManager.CacheFile> = emptyList()

    // L-W9 sequence guards: a newer refresh drops a stale
    // background result (see refreshFilesTab / refreshCacheTab).
    // v0.1.358 (L7): bounded thumbnail work + small cache —
    // was one unbounded Thread per row, re-decoding on scroll.
    private val thumbExecutor =
        java.util.concurrent.Executors.newFixedThreadPool(2)
    private val thumbCache =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, android.graphics.Bitmap>(
                64, 0.75f, true
            ) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, android.graphics.Bitmap>
                ): Boolean = size > 64
            }
        )
    private var refreshFilesSeq = 0
    private var refreshCacheSeq = 0
    // v0.1.364 (H1): cache paths with a Restore copy in flight,
    // so a second Restore tap cannot make a duplicate copy.
    private val restoringPaths =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // 2026-12-06 (L-6): onCreate already refreshes via showTab(),
    // and onResume fires immediately after it — without this flag
    // every open ran two MediaStore queries. Set in onCreate,
    // consumed (cleared) by the first onResume only; returning from
    // another screen later still refreshes, as before.
    private var skipNextResumeRefresh = false

    // Save As: the file being saved, set just before launching the picker.
    private var pendingSaveAsUri: Uri? = null
    // v0.1.364 (M11): expected source size, so a partial copy
    // (storage full mid-copy) is never reported as "Saved".
    private var pendingSaveAsSize = -1L
    private val createDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val src = pendingSaveAsUri
        val expectedSize = pendingSaveAsSize
        pendingSaveAsUri = null
        pendingSaveAsSize = -1L
        // v0.1.260 (audit L-W5): a null src used to return
        // silently — the user saw nothing after picking a
        // destination. The src is now saved/restored (see
        // onSaveInstanceState), so this only fires if the state
        // itself was lost; say so instead of dying silently.
        // uri == null is the user cancelling the picker — no toast.
        if (uri == null) return@registerForActivityResult
        if (src == null) {
            // The picker already created the destination file;
            // remove that empty shell instead of leaving it.
            Thread { deleteSaveAsDestination(uri) }.start()
            toast("Couldn't save — please try Save As again")
            return@registerForActivityResult
        }
        Thread {
            // v0.1.364 (M11): "Saved" only for a FULL copy —
            // copied must equal the expected size (the size
            // captured at launch, re-checked against the source
            // row when it reports one). Any failure deletes the
            // partial destination the picker created, so a
            // truncated file is never mistaken for the result.
            val ok = try {
                var copied = 0L
                val expected = queryUriSize(src)
                    .takeIf { it >= 0L } ?: expectedSize
                val input = contentResolver.openInputStream(src)
                if (input == null) {
                    false
                } else {
                    val output = contentResolver.openOutputStream(uri)
                    if (output == null) {
                        try { input.close() } catch (_: Throwable) { }
                        false
                    } else {
                        input.use { inp ->
                            output.use { out -> copied = inp.copyTo(out) }
                        }
                        if (expected >= 0L) copied == expected
                        else copied > 0L
                    }
                }
            } catch (_: Throwable) {
                false
            }
            if (!ok) deleteSaveAsDestination(uri)
            // 2026-12-06 (W-M2): refresh after a successful Save As,
            // so a copy saved into a Femilaa folder shows at once.
            runOnUiThread {
                toast(if (ok) "Saved" else "Save failed")
                if (ok) refreshFilesTab()
            }
        }.start()
    }

    /** Size the provider reports for [uri], or -1 when unknown. */
    private fun queryUriSize(uri: Uri): Long = try {
        contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.SIZE),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (_: Throwable) {
        -1L
    }

    /** Remove a failed Save As destination (partial/empty file
     *  the system picker created). Best-effort. */
    private fun deleteSaveAsDestination(uri: Uri) {
        try {
            if (!android.provider.DocumentsContract
                    .deleteDocument(contentResolver, uri)
            ) {
                contentResolver.delete(uri, null, null)
            }
        } catch (_: Throwable) {
            try { contentResolver.delete(uri, null, null) }
            catch (_: Throwable) { }
        }
    }

    // Navigation-animation only (Main UI fix): Files is opened from
    // the bottom nav like an in-place tab, so it must not slide in
    // from the right or slide out on return. No Files behaviour
    // changes — only the window transition is suppressed.
    @Deprecated("Deprecated in Java")
    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        // v0.1.260 (audit L-W5): restore the pending Save As
        // source if the activity was recreated while the system
        // picker was open (process death / multi-window resize —
        // rotation itself can't recreate this activity, it is
        // portrait-locked in the manifest, H23).
        savedInstanceState?.getString("pending_save_as_uri")?.let {
            pendingSaveAsUri = try { Uri.parse(it) } catch (_: Throwable) { null }
        }
        pendingSaveAsSize =
            savedInstanceState?.getLong("pending_save_as_size", -1L) ?: -1L
        StatusBar.setup(this, true, bottomNavOwnsNavigationInset = true)
        // Shell: Files content above, shared bottom navigation
        // below — the SAME bar as Home/Favorites/Profile (one
        // builder in ui/MainUi.kt), Files highlighted. Files used
        // to open with NO bottom nav at all (user phone test
        // 2026-12-09: "Files Tab pona Bottom Navigation Hide
        // aaguthu"). Nav UI + tab routing only; Files behaviour
        // below is unchanged.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
            // Raised Scanner circle overlaps the nav top edge:
            // ancestors must not clip it (same chain as Main).
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(root)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Overlap fix (2026-12-12 phone screenshots): content
            // must CLIP its children. With clip off here (copied
            // from Main for the Scanner circle), the file list
            // drew outside its scroll viewport over the Storage /
            // Auto-clear / tab header and up under the status bar
            // while scrolling. The Scanner circle lives in the
            // bottom nav (root sibling), so root keeps clip off
            // and the circle still overlaps the nav top edge;
            // content clipping does not affect it.
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        contentBox = content
        root.addView(content)

        // Header: X + "Files" (flush below the status bar — perfect top place).
        // v0.1.252: the status-bar-height padding was a DOUBLE gap — the
        // system already positions this Activity below the status bar
        // (no edge-to-edge), so adding statusBarHeight() pushed the
        // header ~24dp too low. Now just 4dp, right at the top.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        header.addView(TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            // v0.1.260 (audit L-W6): 48dp touch target (was ~30dp:
            // 22sp text + 4dp padding, no min size).
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = "Files"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(16) }
        })
        content.addView(header)

        // Storage card.
        val storageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(purpleLight)
                setStroke(dp(1), storageCardStroke)
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) }
        }
        storageCard.addView(TextView(this).apply {
            text = "Storage used"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        storageText = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        storageCard.addView(storageText)
        val barTrack = LinearLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat()
                // One clear step above the storage card in both
                // modes, so the empty part of the bar reads.
                setColor(storageTrack)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).apply { topMargin = dp(10) }
        }
        storageBarFill = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat()
                setColor(storageFill)
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(6))
        }
        barTrack.addView(storageBarFill)
        storageCard.addView(barTrack)
        content.addView(storageCard)

        // Segmented tabs: Files | Cache.
        tabContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(chipGrey)
                setStroke(dp(1), tabTrackStroke)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) }
        }
        tabFiles = tabButton("Files", true) { showTab(false) }
        tabCache = tabButton("Cache", false) { showTab(true) }
        tabContainer.addView(tabFiles)
        tabContainer.addView(tabCache)
        content.addView(tabContainer)

        // Files tab content.
        filesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Bottom padding clears the raised Scanner circle
            // overlapping the nav top edge, so the last card is
            // fully visible above the bottom nav.
            setPadding(dp(16), dp(4), dp(16), dp(36))
        }
        filesScroll = ScrollView(this).apply {
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(filesBox)
        }
        // Cache tab content.
        cacheBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(36))
        }
        cacheScroll = ScrollView(this).apply {
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(cacheBox)
        }
        content.addView(filesScroll)
        content.addView(cacheScroll)

        buildFilesTab()
        buildCacheTab()
        refreshStorage()
        showTab(false)
        root.addView(buildMainBottomNav(
            active = MainNavTab.FILES,
            onHome = { returnToMainTab("home") },
            onFavorites = { returnToMainTab("favorites") },
            onScanner = {
                startActivity(Intent(this, ScannerActivity::class.java))
            },
            onFiles = { /* already on Files */ },
            onProfile = { returnToMainTab("profile") }
        ).view)
        // 2026-12-06 (L-6): showTab just refreshed — the onResume
        // that follows immediately must not refresh again.
        skipNextResumeRefresh = true
    }

    /**
     * Bottom-nav tab tap inside Files: return to Main on that tab.
     * Main is underneath in the stack (Files was launched from it),
     * so CLEAR_TOP | SINGLE_TOP brings it forward via onNewIntent
     * with EXTRA_MAIN_TAB, and Files finishes — no stack growth, no
     * slide animation, exactly like an in-place tab switch.
     */
    private fun returnToMainTab(tab: String) {
        val intent = Intent(this, MainActivity::class.java)
            .putExtra(EXTRA_MAIN_TAB, tab)
            .addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        startActivity(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        finish()
    }

    // v0.1.260 (audit L-W5): keep the pending Save As source
    // across recreation (see onCreate restore).
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingSaveAsUri?.let { outState.putString("pending_save_as_uri", it.toString()) }
        outState.putLong("pending_save_as_size", pendingSaveAsSize)
    }

    // 2026-12-06 (W-M2): there was no onResume at all — returning
    // to an already-open Files screen from another tool (save a
    // result, press Back) showed a stale list until the user
    // switched tabs or reopened Files. Refresh the shown tab.
    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7102) refreshFilesTab()
    }

    override fun onResume() {
        super.onResume()
        // 2026-12-06 (L-6): skip the duplicate refresh when onCreate
        // just refreshed (flag consumed here, so only the first
        // onResume after creation skips — returning from another
        // screen still refreshes).
        if (skipNextResumeRefresh) {
            skipNextResumeRefresh = false
            return
        }
        if (showingCache) refreshCacheTab() else refreshFilesTab()
    }

    private fun tabButton(text: String, selected: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { onClick() }
            setTabStyle(selected)
        }
    }

    private fun TextView.setTabStyle(selected: Boolean) {
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            if (selected) {
                setColor(selectedBg)
                setStroke(dp(1), selectedStroke)
            } else setColor(Color.TRANSPARENT)
        }
        setTextColor(if (selected) selectedFg else getColor(R.color.femilaa_text))
    }

    private fun showTab(cache: Boolean) {
        showingCache = cache
        tabFiles.setTabStyle(!cache)
        tabCache.setTabStyle(cache)
        filesScroll.visibility = if (cache) View.GONE else View.VISIBLE
        cacheScroll.visibility = if (cache) View.VISIBLE else View.GONE
        // Auto-clear + cached count are fixed header pieces
        // (Cache tab only), never inside the scrolling list.
        timerCard.visibility = if (cache) View.VISIBLE else View.GONE
        cacheInfo.visibility = if (cache) View.VISIBLE else View.GONE
        if (cache) refreshCacheTab() else refreshFilesTab()
    }

    // ---------------- Storage ----------------

    private fun refreshStorage() {
        try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            val total = stat.blockCountLong * stat.blockSizeLong
            val free = stat.availableBlocksLong * stat.blockSizeLong
            val used = total - free
            val frac = if (total > 0) (used.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else 0.0
            // v0.1.260 (audit L-W9): the cache listing (a recursive
            // walk) ran on the main thread inside this call. StatFs
            // is cheap and stays here; the cache sum moves
            // off-thread and posts the text back.
            Thread {
                val cacheBytes = try {
                    CacheManager.listCacheFiles(this).sumOf { it.size }
                } catch (_: Throwable) {
                    0L
                }
                runOnUiThread {
                    storageText.text = "${FileUtils.formatSize(used)} of ${FileUtils.formatSize(total)}  •  Cache ${FileUtils.formatSize(cacheBytes)}"
                }
            }.start()
            storageBarFill.post {
                val w = (storageBarFill.parent as? View)?.width ?: 0
                if (w > 0) {
                    storageBarFill.layoutParams = LinearLayout.LayoutParams(
                        (w * frac).toInt().coerceAtLeast(dp(4)), dp(6)
                    )
                    storageBarFill.requestLayout()
                }
            }
        } catch (_: Throwable) {
            storageText.text = "Storage info unavailable"
        }
    }

    // ---------------- Files tab ----------------

    private fun buildFilesTab() {
        // Category chips: All / PDF / Video / Image / Audio.
        // Equal width, spread from the left end to the right end
        // (v0.1.252, user: "Left and Right end vara Perfect location
        // la varanum") — no scroll, no wrap, no squeeze.
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        filesBox.addView(chipRow)
        rebuildChips()
    }

    private fun rebuildChips() {
        chipRow.removeAllViews()
        val labels = listOf("All", "PDF", "Video", "Image", "Audio")
        for ((index, label) in labels.withIndex()) {
            val selected = filesFilter == label
            chipRow.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = if (index == labels.lastIndex) 0 else dp(4) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    if (selected) {
                        setColor(selectedBg)
                        setStroke(dp(1), selectedStroke)
                    } else {
                        setColor(chipFace)
                        setStroke(dp(1), chipStroke)
                    }
                }
                setTextColor(if (selected) selectedFg else getColor(R.color.femilaa_text))
                setOnClickListener {
                    filesFilter = label
                    rebuildChips()
                    renderFilesList()
                }
            })
        }
    }

    private fun refreshFilesTab() {
        // v0.1.260 (audit L-W9): the MediaStore queries ran on the
        // main thread (onCreate / tab switch) — jank on large
        // libraries. Query off-thread, post the same list in the
        // same order to the UI. The sequence guard drops a stale
        // result if a newer refresh started meanwhile.
        val seq = ++refreshFilesSeq
        Thread {
            val files = querySavedFiles()
            runOnUiThread {
                if (seq != refreshFilesSeq) return@runOnUiThread
                savedFiles = files
                renderFilesList()
            }
        }.start()
    }

    private fun renderFilesList() {
        // Keep the chip row (child 0); rebuild the list below it.
        while (filesBox.childCount > 1) filesBox.removeViewAt(1)
        val filtered = savedFiles.filter { f ->
            when (filesFilter) {
                // 2026-12-06: crash-log .txt files (text/plain, in
                // Download/Femilaa) count as documents too — they
                // used to appear only under the All chip.
                "PDF" -> f.mime == "application/pdf" || f.mime == "text/plain"
                "Video" -> f.mime.startsWith("video/")
                "Image" -> f.mime.startsWith("image/")
                "Audio" -> f.mime.startsWith("audio/")
                else -> true
            }
        }
        if (filtered.isEmpty()) {
            // v0.1.358 (M16): Android 7-9 without storage
            // permission showed an empty Files with no reason.
            // WRITE_EXTERNAL_STORAGE (already declared,
            // maxSdk 28) implies read there — offer it.
            val needsPerm = Build.VERSION.SDK_INT < 29 &&
                checkSelfPermission(
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            if (needsPerm && savedFiles.isEmpty()) {
                val msg = emptyText(
                    "Storage permission is needed to show saved " +
                        "files on this Android version. Tap here to allow."
                )
                msg.setOnClickListener {
                    try {
                        requestPermissions(
                            arrayOf(
                                android.Manifest.permission
                                    .WRITE_EXTERNAL_STORAGE
                            ), 7102
                        )
                    } catch (_: Throwable) {
                        toast("Allow storage permission in Settings")
                    }
                }
                filesBox.addView(msg)
            } else {
                filesBox.addView(emptyText(
                    if (savedFiles.isEmpty()) "No saved files yet — save a result from any tool and it will appear here."
                    else "No files match."
                ))
            }
            return
        }
        for (f in filtered) filesBox.addView(savedRow(f))
    }

    private fun emptyText(msg: String): TextView {
        return TextView(this).apply {
            text = msg
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(32), dp(16), dp(32))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
    }

    private fun typeIcon(mime: String): Pair<String, Int> {
        return when {
            mime.startsWith("video/") -> "▶" to purple
            mime.startsWith("audio/") -> "♪" to 0xFFF57C00.toInt()
            mime.startsWith("image/") -> "▣" to 0xFF1565C0.toInt()
            mime == "application/pdf" -> "P" to 0xFFC62828.toInt()
            else -> "F" to 0xFF78909C.toInt()
        }
    }

    /** The 64dp tile icon for a file type. Audio uses the proper
     *  vector music note (v0.1.255, user: "Audio ku lam Perfect aa
     *  Icon venum" + "Romba small a iruku") — the "♪" text glyph at
     *  18sp was far too small in the 64dp tile. PDF uses the proper
     *  vector PDF logo (v0.1.256, user: "But P katurathu poor..
     *  Suppose thumbnail issue naa.. Pdf oda logo varalam la") —
     *  the "P" letter was poor; the logo shows when the first-page
     *  thumbnail can't render (the thumbnail covers it when it
     *  loads). Both icons are 36dp (64dp tile minus 14dp padding
     *  each side), white, on the coloured tile. Other types keep
     *  their text glyph. */
    private fun typeIconView(mime: String, color: Int): View {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(AppTheme.bg(color))
        }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        return if (mime.startsWith("audio/")) {
            ImageView(this).apply {
                setImageResource(R.drawable.ic_audio)
                setColorFilter(AppTheme.tint(Color.WHITE))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = bg
                layoutParams = params
            }
        } else if (mime == "application/pdf") {
            ImageView(this).apply {
                setImageResource(R.drawable.ic_pdf_logo)
                setColorFilter(AppTheme.tint(Color.WHITE))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = bg
                layoutParams = params
            }
        } else {
            val (icon, _) = typeIcon(mime)
            TextView(this).apply {
                text = icon
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(AppTheme.text(Color.WHITE))
                background = bg
                layoutParams = params
            }
        }
    }

    private fun savedRow(f: SavedFile): LinearLayout {
        val (icon, color) = typeIcon(f.mime)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(0xFFE0E0E0.toInt()))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        // Small SQUARE thumbnail (v0.1.251): the real video frame / image
        // for video & image files, a coloured square with the type icon
        // for audio / PDF / other. No play circle anymore.
        val thumbBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        thumbBox.addView(typeIconView(f.mime, color))
        val thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(AppTheme.bg(0xFFE0E0E0.toInt()))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            clipToOutline = true
        }
        thumbBox.addView(thumbView)
        row.addView(thumbBox)
        if (f.mime.startsWith("video/") || f.mime.startsWith("image/") || f.mime == "application/pdf") {
            loadThumb(f.uri, f.mime, thumbView)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        texts.addView(TextView(this).apply {
            text = f.name
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val date = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(f.date))
        texts.addView(TextView(this).apply {
            text = "${FileUtils.formatSize(f.size)}  •  $date"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        row.addView(texts)
        // 3-dot menu (no View button anymore).
        row.addView(TextView(this).apply {
            text = "⋮"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener { showFileMenu(it, f) }
        })
        // Tap the row (or its preview) opens the file (v0.1.256,
        // user: "Image Video la lam.. Preview mela tap pana Open
        // aagum. But pdf la varala. Adhayu add pananum") — PDF had
        // no tap-to-open; now every row opens on tap. The 3-dot
        // menu keeps its own click (a clickable child consumes the
        // tap, so the row does not also open). viewSaved already
        // handles every type via ACTION_VIEW.
        row.setOnClickListener { viewSaved(f) }
        return row
    }

    /** Real video frame / image thumbnail, loaded off the main thread.
     * Files tab (MediaStore URIs): loadThumbnail first; for video, if
     * that fails, MediaMetadataRetriever on the URI as a fallback. */
    /** Render a PDF's first page as a small thumbnail (v0.1.256,
     *  user: "Preview varala first.. And Cache screen la Correct aa
     *  varala pdf lam"). Uses Android's built-in PdfRenderer — no
     *  extra library. White background first (PDF pages render
     *  transparent otherwise). Returns null if unreadable. */
    private fun pdfThumb(pfd: ParcelFileDescriptor): android.graphics.Bitmap? {
        return try {
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount < 1) return null
                renderer.openPage(0).use { page ->
                    val w = page.width
                    val h = page.height
                    if (w <= 0 || h <= 0) return null
                    val scale = 128f / maxOf(w, h).toFloat()
                    val bw = maxOf(1, (w * scale).toInt())
                    val bh = maxOf(1, (h * scale).toInt())
                    val bmp = android.graphics.Bitmap.createBitmap(
                        bw, bh, android.graphics.Bitmap.Config.ARGB_8888
                    )
                    android.graphics.Canvas(bmp).drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadThumb(uri: Uri, mime: String, view: ImageView) {
        val cacheKey = "uri:$uri"
        view.tag = cacheKey
        thumbCache[cacheKey]?.let { cached ->
            if (!cached.isRecycled) {
                view.setImageBitmap(cached)
                view.visibility = View.VISIBLE
                return
            }
        }
        thumbExecutor.execute {
            try {
                var bmp: android.graphics.Bitmap? = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        bmp = contentResolver.loadThumbnail(
                            uri, android.util.Size(128, 128), null
                        )
                    } catch (_: Throwable) {
                    }
                }
                if (bmp == null && mime.startsWith("video/")) {
                    bmp = videoFrameFromUri(uri)
                }
                // v0.1.364: Android 7-9 has no loadThumbnail, so
                // Files-tab images showed only the type icon —
                // decode a downsampled copy from the URI stream
                // (also the fallback if loadThumbnail fails).
                if (bmp == null && mime.startsWith("image/")) {
                    bmp = imageThumbFromUri(uri)
                }
                // v0.1.256: PDF gets a real first-page preview too —
                // loadThumbnail() returns nothing for PDFs.
                if (bmp == null && mime == "application/pdf") {
                    try {
                        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                            bmp = pdfThumb(pfd)
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (bmp != null) {
                    val finalBmp = bmp
                    thumbCache[cacheKey] = finalBmp
                    view.post {
                        // v0.1.358 (L7): cached bitmaps are
                        // shared — never recycle them here;
                        // tag check drops stale binds.
                        if (view.tag != cacheKey) return@post
                        view.setImageBitmap(finalBmp)
                        view.visibility = View.VISIBLE
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Cache-file thumbnail (v0.1.252): loadThumbnail() does NOT work
     * for videos through a FileProvider URI (it needs a MediaStore
     * URI) — that is why Cache video rows showed the steel-blue ▶ icon
     * instead of a frame. Cache files are real Files on disk, so use
     * the direct path: MediaMetadataRetriever for video, BitmapFactory
     * (downsampled) for image. Audio / PDF keep the type square. */
    private fun loadCacheThumb(file: File, view: ImageView) {
        val cacheKey = "file:${file.absolutePath}:${file.lastModified()}"
        view.tag = cacheKey
        thumbCache[cacheKey]?.let { cached ->
            if (!cached.isRecycled) {
                view.setImageBitmap(cached)
                view.visibility = View.VISIBLE
                return
            }
        }
        thumbExecutor.execute {
            try {
                val mime = CacheManager.mimeFor(file)
                var bmp: android.graphics.Bitmap? = null
                if (mime.startsWith("video/")) {
                    bmp = videoFrameFromFile(file)
                } else if (mime.startsWith("image/")) {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
                    val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
                    var sample = 1
                    while (longest / sample > 128) sample *= 2
                    val opts = android.graphics.BitmapFactory.Options()
                        .apply { inSampleSize = sample }
                    bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
                } else if (mime == "application/pdf") {
                    // v0.1.256: PDF first-page preview in Cache too.
                    try {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)?.use { pfd ->
                            bmp = pdfThumb(pfd)
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (bmp != null) {
                    val finalBmp = bmp
                    thumbCache[cacheKey] = finalBmp
                    view.post {
                        if (view.tag != cacheKey) return@post
                        view.setImageBitmap(finalBmp)
                        view.visibility = View.VISIBLE
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Downsampled image thumbnail (~128px) from a content URI
     *  (v0.1.364, Android 7-9 Files tab): bounds pass first so a
     *  huge photo is never decoded at full size. Null when the
     *  format cannot be decoded here (type icon stays). */
    private fun imageThumbFromUri(uri: Uri): android.graphics.Bitmap? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { input ->
                android.graphics.BitmapFactory.decodeStream(input, null, bounds)
            } ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (longest / sample > 128) sample *= 2
            val opts = android.graphics.BitmapFactory.Options()
                .apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { input ->
                android.graphics.BitmapFactory.decodeStream(input, null, opts)
            } ?: return null
            scaleDown(bmp, 128)
        } catch (_: Throwable) {
            null
        }
    }

    /** One video frame (~128px), from a content URI. */
    private fun videoFrameFromUri(uri: Uri): android.graphics.Bitmap? {
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(this, uri)
                // v0.1.358 (L7): decode scaled where possible
                // instead of full frame + downscale.
                val frame = if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(
                        1_000_000,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        128, 128
                    )
                } else {
                    retriever.getFrameAtTime(
                        1_000_000,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                } ?: return null
                scaleDown(frame, 128)
            } finally {
                try { retriever.release() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** One video frame (~128px), from a real file path. */
    private fun videoFrameFromFile(file: File): android.graphics.Bitmap? {
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val frame = if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(
                        1_000_000,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        128, 128
                    )
                } else {
                    retriever.getFrameAtTime(
                        1_000_000,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                } ?: return null
                scaleDown(frame, 128)
            } finally {
                try { retriever.release() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun scaleDown(bmp: android.graphics.Bitmap, maxSide: Int): android.graphics.Bitmap {
        val longest = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
        if (longest <= maxSide) return bmp
        val scale = maxSide.toFloat() / longest.toFloat()
        val scaled = android.graphics.Bitmap.createScaledBitmap(
            bmp, (bmp.width * scale).toInt(),
            (bmp.height * scale).toInt(), true
        )
        if (scaled !== bmp) bmp.recycle()
        return scaled
    }

    private fun viewSaved(f: SavedFile) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(f.uri, f.mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            // v0.1.257: same as viewFile — no createChooser, so a
            // tap opens straight in the default app instead of
            // forcing the "Open with" list every time.
            startActivity(intent)
        } catch (_: Throwable) {
            toast("No app can open this file")
        }
    }

    /** Professional 3-dot menu: Open, Share, Download, Save As. */
    private fun showFileMenu(anchor: View, f: SavedFile) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add("Open")
        popup.menu.add("Rename")
        popup.menu.add("Share")
        popup.menu.add("Download")
        popup.menu.add("Save As")
        popup.menu.add("Delete")
        popup.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Open" -> viewSaved(f)
                "Rename" -> renameSavedFile(f)
                "Share" -> shareFile(f)
                "Download" -> downloadFile(f)
                "Save As" -> saveAsFile(f)
                "Delete" -> deleteSavedFile(f)
            }
            true
        }
        popup.show()
    }

    /** Delete a saved file (v0.1.255, user: "Menu last aa Delete um
     *  add pananum"). Asks once before deleting — Files are the
     *  user's permanent saves, not expiring cache. MediaStore
     *  delete via the file's own URI (app-owned, so allowed). */
    private fun deleteSavedFile(f: SavedFile) {
        com.hakunaa.app.core.AppTheme.platformAlertBuilder(this)
            .setTitle("Delete file?")
            .setMessage("Delete \"${f.name}\" permanently?")
            .setPositiveButton("Delete") { _, _ ->
                try {
                    val rows = contentResolver.delete(f.uri, null, null)
                    if (rows > 0) {
                        toast("Deleted")
                        refreshFilesTab()
                    } else {
                        toast("Delete failed — please try again")
                    }
                } catch (_: Throwable) {
                    toast("Delete failed — please try again")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Rename a saved file (v0.1.252, user: "Files Section la 3 Dot
     * la Rename um add panitu"). MediaStore DISPLAY_NAME update —
     * these files were saved by Femilaa, so the app owns them and
     * the rename is allowed. The extension stays fixed; only the
     * base name is editable. */
    private fun renameSavedFile(f: SavedFile) {
        val base = f.name.substringBeforeLast('.', f.name)
        val ext = f.name.substringAfterLast('.', "")
        val input = android.widget.EditText(this).apply {
            setTextColor(getColor(R.color.femilaa_text))
            setHintTextColor(getColor(R.color.femilaa_text_secondary))
            setText(base)
            setSelection(text.length)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        com.hakunaa.app.core.AppTheme.platformAlertBuilder(this)
            .setTitle("Rename file")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newBase = input.text.toString().trim()
                if (newBase.isEmpty()) {
                    toast("Name cannot be empty")
                    return@setPositiveButton
                }
                // v0.1.260 (audit L-W4): "/" (or "\") in a DISPLAY_NAME
                // just fails the update opaquely ("Rename failed").
                // Reject it up front with the reason.
                if (newBase.contains("/") || newBase.contains("\\")) {
                    toast("Name can't contain /")
                    return@setPositiveButton
                }
                if (newBase == base) return@setPositiveButton
                val newName = if (ext.isNotEmpty()) "$newBase.$ext" else newBase
                // v0.1.356: never overwrite another saved file
                // with the same name.
                try {
                    val clash = querySavedFiles().any {
                        it.uri != f.uri &&
                            it.name.equals(newName, ignoreCase = true)
                    }
                    if (clash) {
                        toast("A file with that name already exists")
                        return@setPositiveButton
                    }
                } catch (_: Throwable) {
                }
                try {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, newName)
                    }
                    val rows = contentResolver.update(f.uri, values, null, null)
                    if (rows > 0) {
                        toast("Renamed")
                        refreshFilesTab()
                    } else {
                        toast("Rename failed — please try again")
                    }
                } catch (_: Throwable) {
                    toast("Rename failed — please try again")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shareFile(f: SavedFile) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = f.mime
                putExtra(Intent.EXTRA_STREAM, f.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share"))
        } catch (_: Throwable) {
            toast("Share failed")
        }
    }

    /** "Download" = save a copy into the Downloads folder.
     *  2026-12-06 (W-H1): the MediaStoreSaver.save call ran inside
     *  runOnUiThread — copying a whole (hundreds of MB) video on
     *  the UI thread froze the screen and risked ANR. The temp
     *  copy was already backgrounded; the save now is too, and
     *  only the toast + refresh come back to the UI thread.
     *  2026-12-06 (W-H3): any MIME containing "*" is treated as
     *  unknown and derived from the extension — the old guard
     *  only excluded "* / *", so CacheManager's "video/ *" /
     *  "image/ *" / "audio/ *" were stored literally as the
     *  Downloads row's MIME_TYPE. 2026-12-06 (W-M2): refresh
     *  after a successful Download. Folder name in the toast
     *  corrected: the real path is Download/Femilaa, not
     *  Downloads/Femilaa. */
    private fun downloadFile(f: SavedFile) {
        Thread {
            val tmp = uriToTempFile(f.uri, f.name)
            if (tmp == null) {
                runOnUiThread { toast("Download failed") }
                return@Thread
            }
            // v0.1.260 (audit H19/H21): pass the file's REAL mime
            // type — Kind.LOG defaults to "text/plain", so a
            // downloaded video was stored as text: it never showed
            // under the Video chip and opened in a text viewer.
            // Fall back to the extension when MediaStore has no mime.
            // 2026-12-06 (W-M1): extensions MimeTypeMap doesn't know
            // (.m2ts/.mts, .flv, .heic, .avif, .opus) used to fall
            // through to null, so MediaStoreSaver stored the Kind.LOG
            // default text/plain — a video downloaded as text/plain
            // showed under the PDF chip and opened in a text viewer.
            // The explicit map wins (same entries as WhatsApp's
            // mimeForExt, plus the MPEG-TS containers); everything
            // else resolves exactly as today (stored MIME, then
            // MimeTypeMap), so no other extension changes MIME.
            val ext = f.name.substringAfterLast(".", "").lowercase()
            val mime = explicitMimeFor(ext)
                ?: f.mime.takeIf { it.isNotBlank() && !it.contains("*") }
                ?: android.webkit.MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(ext)
            val saved = MediaStoreSaver.save(
                this, tmp, MediaStoreSaver.Kind.LOG, f.name, mime
            )
            try { tmp.delete() } catch (_: Throwable) { }
            runOnUiThread {
                if (saved != null) {
                    toast("Downloaded to Download/Femilaa")
                    refreshFilesTab()
                } else {
                    toast("Download failed")
                }
            }
        }.start()
    }

    /** "Save As" = system picker, user chooses where + what name. */
    private fun saveAsFile(f: SavedFile) {
        pendingSaveAsUri = f.uri
        pendingSaveAsSize = f.size
        createDocLauncher.launch(f.name)
    }

    private fun uriToTempFile(uri: Uri, name: String): File? {
        return try {
            val tmp = File(cacheDir, "dl_${System.currentTimeMillis()}_$name")
            // 2026-12-06: openInputStream() can return null — the old
            // code then returned the (never created) File anyway, a
            // phantom the later save failed on. Null stream = null.
            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { inputStream ->
                tmp.outputStream().use { output -> inputStream.copyTo(output) }
            }
            tmp
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------- Cache tab ----------------

    // Timer control (v0.1.251): a professional button, not 7 chips.
    // A clean/timer icon + the current duration; tap it and the times
    // appear in a popup menu (user: "Oru Button inside like Dustbin
    // Clean timer Icon potu.. Adhu press pana Times varra mathiri").
    private lateinit var timerValueText: TextView

    private fun buildCacheTab() {
        timerCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(0xFFE0E0E0.toInt()))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) }
            visibility = View.GONE
            setOnClickListener { showTimerMenu(it) }
        }
        // Dustbin icon (v0.1.252, user: "Auto Clear la Icon Perfect
        // a vera try panu.. Dustbin mari") — the clock ◷ is replaced
        // by the trash icon (ic_delete, white on steel blue).
        timerCard.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_delete)
            setColorFilter(AppTheme.tint(Color.WHITE))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(purple)
            }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        })
        val timerTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        timerTexts.addView(TextView(this).apply {
            text = "Auto-clear cache"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
        })
        timerValueText = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        timerTexts.addView(timerValueText)
        timerCard.addView(timerTexts)
        timerCard.addView(TextView(this).apply {
            text = "▼"
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(dp(12), dp(8), dp(4), dp(8))
        })
        // Fixed header stack (2026-12-12 overlap fix): title,
        // Storage used, Auto-clear cache, Files/Cache tabs,
        // cached count — then the list scrolls below the header
        // only. Auto-clear sits between Storage and the tabs;
        // the count sits below the tabs. Both Cache-tab only
        // (showTab toggles them), same design/text as before.
        contentBox.addView(timerCard, contentBox.indexOfChild(tabContainer))
        cacheInfo = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) }
        }
        contentBox.addView(cacheInfo, contentBox.indexOfChild(tabContainer) + 1)
        cacheEmpty = TextView(this).apply {
            text = "No cached files — unsaved results from tools will appear here."
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            // v0.1.256 (user 2026-12-03 19:26 IST: "No cached
            // files... Antha message Inu keela Center a varanum")
            // — top padding 32dp -> 80dp so the message sits a
            // bit lower, still centred.
            setPadding(dp(16), dp(80), dp(16), dp(32))
            visibility = View.GONE
        }
        cacheBox.addView(cacheEmpty)
        cacheListBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        cacheBox.addView(cacheListBox)
    }

    /** Tap the timer button → the 7 times appear, current one checked.
     *  v0.1.255 (user 2026-12-03 18:10 IST): the menu opens on the
     *  RIGHT side (Gravity.END) — it used to open on the left. */
    private fun showTimerMenu(anchor: View) {
        val current = CacheManager.getDurationMinutes(this)
        val popup = PopupMenu(this, anchor, Gravity.END)
        for (mins in CacheManager.DURATIONS_MINUTES) {
            val label = CacheManager.durationLabel(mins)
            popup.menu.add(if (mins == current) "✓ $label" else label)
        }
        popup.setOnMenuItemClickListener { item ->
            val label = item.title.toString().removePrefix("✓ ").trim()
            val mins = CacheManager.DURATIONS_MINUTES.firstOrNull {
                CacheManager.durationLabel(it) == label
            } ?: return@setOnMenuItemClickListener true
            CacheManager.setDurationMinutes(this, mins)
            refreshCacheTab()
            toast("Cache clears after ${CacheManager.durationLabel(mins)}")
            true
        }
        popup.show()
    }

    private fun refreshCacheTab() {
        // v0.1.260 (audit L-W9): clean + list ran on the main thread
        // (tab switch) — same jank risk as the Files tab. Off-thread,
        // same lists and order, posted back to the UI.
        val seq = ++refreshCacheSeq
        Thread {
            val cleared = CacheManager.cleanExpired(this)
            val files = CacheManager.listCacheFiles(this)
            runOnUiThread {
                if (seq != refreshCacheSeq) return@runOnUiThread
                cacheFiles = files
                // v0.1.260 (audit M-W7): the old label promised
                // "after saving", but expiry is computed from
                // file.lastModified() — moveUnsavedToCache resets
                // it to the move time, while direct femilaa_*
                // outputs keep their creation time (a WhatsApp
                // result optimized for 4 min with a 5-min timer
                // expired 1 min after appearing in Cache). The
                // wording now matches the real behaviour.
                timerValueText.text =
                    "Clears ${CacheManager.durationLabel(CacheManager.getDurationMinutes(this))} after the file was last modified"
                renderCacheList(cleared)
                refreshStorage()
            }
        }.start()
    }

    private fun renderCacheList(cleared: Int = 0) {
        cacheListBox.removeAllViews()
        val filtered = cacheFiles
        cacheEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        val totalBytes = cacheFiles.sumOf { it.size }
        cacheInfo.text = if (cacheFiles.isEmpty()) {
            if (cleared > 0) "$cleared expired file${if (cleared == 1) "" else "s"} cleared."
            else "Unsaved results stay here until they expire."
        } else {
            "${cacheFiles.size} cached file${if (cacheFiles.size == 1) "" else "s"} • ${FileUtils.formatSize(totalBytes)}" +
                if (cleared > 0) " • $cleared expired cleared" else ""
        }
        // v0.1.256 (user 2026-12-03 19:26 IST: "Antha Unsaved..
        // Message same place laa, Center la irukanum") — the
        // empty-state message ("Unsaved results...") is centred
        // (same place, just centred); the count ("1 cached
        // file • 4.4 MB") stays left-aligned as before.
        cacheInfo.gravity = if (cacheFiles.isEmpty()) Gravity.CENTER else Gravity.START
        for (entry in filtered) cacheListBox.addView(cacheRow(entry))
    }

    /** Cache rows display exactly like Files rows (v0.1.251): white card,
     * small square thumbnail, name + meta, 3-dot menu. The menu holds
     * Open, Rename, Restore, Share, Download, Save As, Delete —
     * Restore moves the file to Files. */
    private fun cacheRow(entry: CacheManager.CacheFile): LinearLayout {
        val mime = CacheManager.mimeFor(entry.file)
        val (icon, color) = typeIcon(mime)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.border(0xFFE0E0E0.toInt()))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        // Small square thumbnail, same as Files rows.
        val thumbBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        thumbBox.addView(typeIconView(mime, color))
        val thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(AppTheme.bg(0xFFE0E0E0.toInt()))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            clipToOutline = true
        }
        thumbBox.addView(thumbView)
        row.addView(thumbBox)
        if (mime.startsWith("video/") || mime.startsWith("image/") || mime == "application/pdf") {
            loadCacheThumb(entry.file, thumbView)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        texts.addView(TextView(this).apply {
            text = entry.displayName
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val leftMs = CacheManager.timeLeftMs(this, entry.file)
        val dateTime = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault())
            .format(Date(entry.lastModified))
        texts.addView(TextView(this).apply {
            text = "${FileUtils.formatSize(entry.size)} • ${entry.tool} • $dateTime • ${CacheManager.formatTimeLeft(leftMs)}"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            // v0.1.260 (audit L-W3): the four-part meta line wrapped
            // to 3 lines on a 360dp screen — cap it at 2 lines.
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        row.addView(texts)
        row.addView(TextView(this).apply {
            text = "⋮"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text_secondary))
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener { showCacheMenu(it, entry) }
        })
        // Tap the row (or its preview) opens the file (v0.1.256) —
        // same as the Files tab: PDF (and every type) opens on tap
        // via ACTION_VIEW. The 3-dot menu keeps its own click.
        row.setOnClickListener { viewFile(entry.file) }
        return row
    }

    /** Cache 3-dot menu: Open, Rename, Restore, Share, Download, Save As, Delete.
     *  v0.1.260 (audit L-W8): the Cache menu had no Rename /
     *  Download / Save As while the Files menu had all three.
     *  Download and Save As reuse the Files implementations
     *  (via a SavedFile built on the cache file's FileProvider
     *  URI); Rename renames the file on disk (a MediaStore
     *  DISPLAY_NAME update does not apply to cache files). */
    private fun showCacheMenu(anchor: View, entry: CacheManager.CacheFile) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add("Open")
        popup.menu.add("Rename")
        popup.menu.add("Restore")
        popup.menu.add("Share")
        popup.menu.add("Download")
        popup.menu.add("Save As")
        popup.menu.add("Delete")
        popup.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Open" -> viewFile(entry.file)
                "Rename" -> renameCacheFile(entry)
                "Restore" -> restoreFile(entry)
                "Share" -> shareCacheFile(entry.file)
                "Download" -> downloadCacheFile(entry)
                "Save As" -> saveAsCacheFile(entry)
                "Delete" -> deleteCacheFile(entry.file)
            }
            true
        }
        popup.show()
    }

    /** A SavedFile view of a cache file, so the Files tab's
     *  Download / Save As implementations can be reused as-is
     *  (they only need a readable URI + name + mime). */
    // v0.1.363: background share preparation for Download /
    // Save As too (large cache file copy must not freeze UI).
    private fun cacheSavedFileAsync(
        entry: CacheManager.CacheFile,
        onResult: (SavedFile?) -> Unit
    ) {
        SharedFiles.uriForAsync(this, entry.file) { uri ->
            if (isDestroyed || isFinishing) return@uriForAsync
            onResult(
                uri?.let {
                    SavedFile(
                        it, entry.file.name, entry.size,
                        entry.lastModified, CacheManager.mimeFor(entry.file)
                    )
                }
            )
        }
    }

    private fun downloadCacheFile(entry: CacheManager.CacheFile) {
        cacheSavedFileAsync(entry) { f ->
            if (f == null) toast("Download failed") else downloadFile(f)
        }
    }

    private fun saveAsCacheFile(entry: CacheManager.CacheFile) {
        cacheSavedFileAsync(entry) { f ->
            if (f == null) toast("Save failed") else saveAsFile(f)
        }
    }

    /** Rename a cached file (v0.1.260, audit L-W8): same dialog
     *  and rules as the Files rename (extension fixed, blank
     *  and "/" rejected up front), but a plain on-disk rename —
     *  cache files have no MediaStore row to update. */
    private fun renameCacheFile(entry: CacheManager.CacheFile) {
        // v0.1.358 (M15): never rename a file a tool is using.
        if (CacheManager.isInUse(entry.file)) {
            toast("This file is in use — finish that tool first")
            return
        }
        val base = entry.file.nameWithoutExtension
        val ext = entry.file.name.substringAfterLast('.', "")
        val input = android.widget.EditText(this).apply {
            setTextColor(getColor(R.color.femilaa_text))
            setHintTextColor(getColor(R.color.femilaa_text_secondary))
            setText(base)
            setSelection(text.length)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        com.hakunaa.app.core.AppTheme.platformAlertBuilder(this)
            .setTitle("Rename file")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newBase = input.text.toString().trim()
                if (newBase.isEmpty()) {
                    toast("Name cannot be empty")
                    return@setPositiveButton
                }
                if (newBase.contains("/") || newBase.contains("\\")) {
                    toast("Name can't contain /")
                    return@setPositiveButton
                }
                if (newBase == base) return@setPositiveButton
                // 2026-12-06 (L-4): the pre-filled name carries the
                // cache prefix (femilaa_/wa_/export_) that
                // isCacheFile requires — deleting it renamed the file
                // out of the Cache list until expiry deleted it.
                // Re-add the file's OWN prefix if the new name lost
                // it; a name that already starts with it is left
                // exactly as typed. (Only cache rows reach this
                // dialog, so a prefix is always present.)
                val prefix = when {
                    base.startsWith("femilaa_") -> "femilaa_"
                    base.startsWith("wa_") -> "wa_"
                    base.startsWith("export_") -> "export_"
                    else -> ""
                }
                val enforcedBase =
                    if (prefix.isNotEmpty() && !newBase.startsWith(prefix)) prefix + newBase
                    else newBase
                if (enforcedBase == base) return@setPositiveButton
                val newName = if (ext.isNotEmpty()) "$enforcedBase.$ext" else enforcedBase
                try {
                    val dest = File(entry.file.parentFile, newName)
                    // v0.1.356: renameTo overwrites on Linux —
                    // refuse instead of destroying the other file.
                    if (dest.exists()) {
                        toast("A file with that name already exists")
                        return@setPositiveButton
                    }
                    if (entry.file.renameTo(dest)) {
                        toast("Renamed")
                        refreshCacheTab()
                    } else {
                        toast("Rename failed — please try again")
                    }
                } catch (_: Throwable) {
                    toast("Rename failed — please try again")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Exact MIME for extensions MimeTypeMap does not know (W-M1):
     *  same entries as WhatsAppOptimizeActivity.mimeForExt, plus the
     *  MPEG-TS containers .m2ts/.mts. Null for everything else —
     *  the caller falls back to the stored MIME / MimeTypeMap. */
    private fun explicitMimeFor(ext: String): String? {
        return when (ext.lowercase()) {
            "m2ts", "mts" -> "video/mp2t"
            "flv" -> "video/x-flv"
            "heic" -> "image/heic"
            "avif" -> "image/avif"
            "opus" -> "audio/opus"
            else -> null
        }
    }

    /** Exact MIME for a cache file (2026-12-06, W-H3): MimeTypeMap
     *  first — CacheManager.mimeFor returns class wildcards
     *  ("video/ *", "image/ *") which are fine for a chip filter
     *  but malformed as a stored MIME or a share/view type, and
     *  exact-MIME consumers can fail to recognise the file. */
    private fun exactMimeFor(file: File): String {
        val ext = file.name.substringAfterLast(".", "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(ext) ?: CacheManager.mimeFor(file)
    }

    private fun shareCacheFile(file: File) {
        // v0.1.363: background share preparation.
        SharedFiles.uriForAsync(this, file) { uri ->
            if (isDestroyed || isFinishing) return@uriForAsync
            try {
                if (uri == null) throw IllegalStateException()
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = exactMimeFor(file)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Share"))
            } catch (_: Throwable) {
                toast("Share failed")
            }
        }
    }

    private fun deleteCacheFile(file: File) {
        // v0.1.358 (M15): never delete a file a tool is using.
        if (CacheManager.isInUse(file)) {
            toast("This file is in use — finish that tool first")
            return
        }
        try {
            if (file.delete()) {
                toast("Deleted")
                refreshCacheTab()
            } else toast("Delete failed")
        } catch (_: Throwable) {
            toast("Delete failed")
        }
    }

    private fun restoreFile(entry: CacheManager.CacheFile) {
        // v0.1.364 (H1): same in-use guard as Delete/Rename —
        // Restore deletes the cache source after copying, so
        // restoring a live tool result destroyed the file its
        // result screen was still showing/saving from.
        if (CacheManager.isInUse(entry.file)) {
            toast("This file is in use — finish that tool first")
            return
        }
        if (!restoringPaths.add(entry.file.absolutePath)) {
            toast("Restore already in progress")
            return
        }
        // 2026-12-06 (W-H1): MediaStoreSaver.save copies the whole
        // file — on the MAIN thread a large video froze the UI and
        // risked ANR (same fix as downloadFile above and WhatsApp
        // saveResult). The save runs on a background thread now;
        // only the toast + refresh come back to the UI thread.
        Thread {
            try {
                // Re-check on the worker: the file may have become
                // a live result between the tap and the copy.
                if (CacheManager.isInUse(entry.file)) {
                    runOnUiThread {
                        restoringPaths.remove(entry.file.absolutePath)
                        toast("This file is in use — finish that tool first")
                    }
                    return@Thread
                }
                val (kind, displayName) = CacheManager.restoreTarget(entry.file)
                val uri = MediaStoreSaver.save(this, entry.file, kind, displayName)
                runOnUiThread {
                    restoringPaths.remove(entry.file.absolutePath)
                    if (uri != null) {
                        // Became in use DURING the copy: keep the
                        // cache source (the restored copy is safe
                        // in Files) instead of deleting a live
                        // result from under its screen.
                        if (!CacheManager.isInUse(entry.file)) {
                            try { entry.file.delete() } catch (_: Throwable) { }
                        }
                        // 2026-12-06: the Restore toast named no folder;
                        // it now names the real one (Movies/Femilaa,
                        // Pictures/Femilaa, Documents/Femilaa or
                        // Music/Femilaa, per kind).
                        toast("Restored to ${kind.folder}")
                        refreshCacheTab()
                        refreshFilesTab()
                    } else {
                        toast("Restore failed — please try again")
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    restoringPaths.remove(entry.file.absolutePath)
                    toast("Restore failed — please try again")
                }
            }
        }.start()
    }

    private fun viewFile(file: File) {
        // v0.1.363: background share preparation.
        SharedFiles.uriForAsync(this, file) { uri ->
            if (isDestroyed || isFinishing) return@uriForAsync
        try {
            if (uri == null) throw IllegalStateException()
            val intent = Intent(Intent.ACTION_VIEW).apply {
                // 2026-12-06 (W-H3): exact MIME, not the "video/*"
                // class wildcard from mimeFor.
                setDataAndType(uri, exactMimeFor(file))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            // v0.1.257 (user 2026-12-03 20:27 IST: "Cache la video
            // tap pana Open aagama... Open with pothu yen...
            // Epayu Pola open agalam laa"): do NOT wrap in
            // createChooser — it FORCES the "Open with" app list
            // every tap, even when the user already has a default
            // player. startActivity(intent) opens straight in the
            // default app (and only shows a chooser when no
            // default is set, where the user can pick "Always").
            startActivity(intent)
        } catch (_: Throwable) {
            toast("No app can open this file")
        }
        }
    }

    // ---------------- Files tab data ----------------

    private data class SavedFile(
        val uri: Uri,
        val name: String,
        val size: Long,
        val date: Long,
        val mime: String
    )

    /** Everything the app saved into its Femilaa folders, newest first. */
    private fun querySavedFiles(): List<SavedFile> {
        val out = mutableListOf<SavedFile>()
        val resolver = contentResolver
        fun query(
            collection: Uri,
            folder: String,
            mimeFilter: String?,
            kind: String
        ) {
            try {
                val projection = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED,
                    MediaStore.MediaColumns.MIME_TYPE
                )
                // v0.1.356: RELATIVE_PATH exists only on
                // API 29+ — on Android 7-9 every query threw
                // and the Files tab was always empty. There,
                // match the DATA path suffix instead.
                val selection: StringBuilder
                val args: MutableList<String>
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    selection = StringBuilder(
                        "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
                    )
                    args = mutableListOf(folder)
                } else {
                    selection = StringBuilder(
                        "${MediaStore.MediaColumns.DATA} LIKE ?"
                    )
                    args = mutableListOf("%/$folder%")
                }
                if (mimeFilter != null) {
                    selection.append(" AND ${MediaStore.MediaColumns.MIME_TYPE} = ?")
                    args.add(mimeFilter)
                }
                resolver.query(
                    collection, projection, selection.toString(), args.toTypedArray(),
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { c ->
                    val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val dateIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    val mimeIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    while (c.moveToNext()) {
                        val id = c.getLong(idIdx)
                        out.add(
                            SavedFile(
                                ContentUris.withAppendedId(collection, id),
                                c.getString(nameIdx) ?: kind,
                                c.getLong(sizeIdx),
                                c.getLong(dateIdx) * 1000L,
                                c.getString(mimeIdx) ?: "*/*"
                            )
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        }
        // EXTERNAL_CONTENT_URI (deprecated but works on all API levels,
        // minSdk 24) — the VOLUME_EXTERNAL_PRIMARY variants need API 29+.
        // RELATIVE_PATH also needs API 29; the query() try/catch returns
        // empty on older devices, so the Files tab just shows fewer
        // files there (user's phone is Android 15).
        val videoUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val audioUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val imageUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val filesUri = MediaStore.Files.getContentUri("external")
        query(videoUri, "Movies/Femilaa/", null, "Video")
        query(audioUri, "Music/Femilaa/", null, "Audio")
        query(imageUri, "Pictures/Femilaa/", null, "Image")
        query(filesUri, "Documents/Femilaa/", "application/pdf", "PDF")
        // v0.1.260 (audit H19): the Downloads folder was never
        // queried, so a downloaded copy never appeared in the Files
        // tab. The Files collection covers Download/ too, so no new
        // collection (and no API-29-only Downloads class) is needed.
        query(filesUri, "Download/Femilaa/", null, "Download")
        // Legacy pre-rename folders: files saved as Hakunaa stay visible.
        query(videoUri, "Movies/Hakunaa/", null, "Video")
        query(audioUri, "Music/Hakunaa/", null, "Audio")
        query(imageUri, "Pictures/Hakunaa/", null, "Image")
        query(filesUri, "Documents/Hakunaa/", "application/pdf", "PDF")
        query(filesUri, "Download/Hakunaa/", null, "Download")
        return out.sortedByDescending { it.date }
    }

    // ---------------- helpers ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
