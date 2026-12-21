package com.hakunaa.app

import com.femilaa.app.R

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.files.FilesActivity
import com.hakunaa.app.scanner.ScannerActivity
import com.hakunaa.app.ui.EXTRA_MAIN_TAB
import com.hakunaa.app.ui.MainNavTab
import com.hakunaa.app.ui.buildMainBottomNav
import com.hakunaa.app.ui.dp
import com.hakunaa.app.ui.dpF

/**
 * Help & FAQ (approved mockups help-faq-pro3 + contact-support-popup2,
 * 2026-12-13): full-screen professional help opened from the Profile
 * "Help & FAQ" row, replacing the old plain dialog.
 *
 * - Search bar filters questions live; the six topic tiles
 *   (PDF / Video / Image / Scanner / WhatsApp / Files, identity
 *   colours) filter by category; default is Popular questions.
 * - Expandable question cards, all closed by default, one open
 *   at a time on tap, chevron rotates.
 * - "Still need help?" card: Contact support (bottom sheet with
 *   Email + Telegram, no Cancel text — swipe down / outside tap
 *   closes) and Request a Tool (mail compose to the support inbox).
 * - Same bottom navigation as Profile (Profile highlighted), back
 *   arrow returns to Profile underneath.
 *
 * Colours are chosen AT CREATION through [AppTheme.pick] light/dark
 * pairs sampled from the approved mockups — nothing is mutated after
 * creation, so Light and Dark are both exact (AppTheme rule).
 * Answers describe only behaviour that exists in the app today.
 */
class HelpFaqActivity : AppCompatActivity() {

    // ------------------------------------------------------------------
    // Content
    // ------------------------------------------------------------------

    private data class Faq(
        val id: String,
        val category: String,
        val question: String,
        val answer: String,
        val popular: Boolean = false
    )

    private data class Topic(
        val name: String,
        val icon: Int,
        val identityLight: Int,
        val identityDark: Int,
        val softLight: Int,
        val softDark: Int
    )

    private val topics = listOf(
        Topic("PDF", R.drawable.ic_pdf,
            Color.parseColor("#0B57D0"), Color.parseColor("#71A4F4"),
            Color.parseColor("#DCE9FD"), AppTheme.TILE_PDF),
        Topic("Video", R.drawable.ic_help_play,
            Color.parseColor("#D81B60"), Color.parseColor("#F27AA8"),
            Color.parseColor("#FCE4F1"), AppTheme.TILE_VIDEO),
        Topic("Image", R.drawable.ic_image,
            Color.parseColor("#00897B"), Color.parseColor("#35C4B5"),
            Color.parseColor("#D7F2EC"), AppTheme.TILE_IMAGE),
        Topic("Scanner", R.drawable.ic_main_scanner,
            Color.parseColor("#039BE5"), Color.parseColor("#4FC3F7"),
            Color.parseColor("#D9F1FD"), Color.parseColor("#17384A")),
        Topic("WhatsApp", R.drawable.ic_help_whatsapp,
            Color.parseColor("#128C7E"), Color.parseColor("#25D366"),
            Color.parseColor("#D9F2E3"), AppTheme.TILE_WHATSAPP),
        Topic("Files", R.drawable.ic_main_folder,
            Color.parseColor("#5B82A6"), Color.parseColor("#8FB0CC"),
            Color.parseColor("#E4EAF6"), Color.parseColor("#26324A"))
    )

    private val faqs = listOf(
        // ---- Popular (approved set; no WhatsApp 16 MB question) ----
        Faq("uploaded", "General", "Are my files uploaded anywhere?",
            "No. Everything runs 100% on your device. Your files are " +
                "never uploaded, and no account is needed.",
            popular = true),
        Faq("saved_where", "General", "Where do saved files go?",
            "A result is saved only when you tap Save. Saved files go " +
                "to the Femilaa folders on your phone — Pictures/Femilaa " +
                "for images, Movies/Femilaa for videos, Documents/Femilaa " +
                "for PDFs — and they also appear in the Files tab. " +
                "Unsaved results stay in the cache for a short time.",
            popular = true),
        Faq("cache_stay", "General", "How long do cache files stay?",
            "Unsaved results auto-clear after 5 minutes by default. " +
                "You can change this in Profile → Cache auto-clear " +
                "(5 minutes up to 24 hours). Save a result, or Restore " +
                "it from Files → Cache, to keep it permanently.",
            popular = true),
        Faq("scanner_permission", "Scanner",
            "Scanner permission denied. What now?",
            "You can still scan: pick photos from the gallery inside " +
                "Scanner instead of using the camera. To allow the " +
                "camera later, open your phone Settings → Apps → " +
                "Femilaa → Permissions → Camera and choose Allow.",
            popular = true),
        Faq("pin_favorites", "General", "How do I pin favorite tools?",
            "Open the Favorites tab, tap + Add favorite, choose a " +
                "category and tap a tool to pin it. Pinned tools open " +
                "directly from Favorites. Long-press a pinned tool to " +
                "remove it.",
            popular = true),
        Faq("free_premium", "General", "Is the app free? Premium later?",
            "Yes — Femilaa is free, with no account and no ads. " +
                "Premium features may be added later; there is nothing " +
                "to pay for now.",
            popular = true),

        // ---- PDF ----
        Faq("pdf_already", "PDF",
            "Smart Compress says \"Already optimized\". Why?",
            "Even the strongest Smart settings could not shrink that " +
                "PDF by 5% or more, so Femilaa keeps your original " +
                "instead of giving you a bigger or worse file."),
        Faq("pdf_which", "PDF", "Which Smart Compress result should I save?",
            "Smart shows only results that are smaller than your " +
                "original. \"Best\" balances quality and size for most " +
                "files; pick a smaller level when the smallest file " +
                "matters most. Nothing is saved until you tap Save."),
        Faq("pdf_password", "PDF", "Can I add or remove a PDF password?",
            "Yes. Protect / Unlock in PDF Tools adds a password to a " +
                "PDF, and removes one when you know the current " +
                "password. Keep the password safe — without it, a " +
                "protected PDF cannot be opened."),

        // ---- Video ----
        Faq("video_bigger", "Video",
            "Can a Smart Compress result be bigger than my video?",
            "No. Smart results are never bigger than the original. " +
                "If no smaller result is possible, Femilaa shows " +
                "\"Already optimized\" and you keep your original video."),
        Faq("video_multi", "Video", "Can I compress many videos at once?",
            "Yes. Multi Compress in Video Tools lets you queue several " +
                "videos and compress them one after another, with a " +
                "progress notification while they run."),
        Faq("video_slow", "Video", "Why does video compress take time?",
            "Compression happens on your phone, not on a server, so " +
                "long or high-resolution videos take longer. You can " +
                "leave the app while it runs — a notification shows " +
                "the progress."),

        // ---- Image ----
        Faq("image_smart", "Image", "What does Image Smart Compress do?",
            "It prepares several smaller versions of your photo in " +
                "its original format, never bigger than the original, " +
                "so you can compare quality and size before saving. " +
                "WebP is offered separately."),
        Faq("image_metadata", "Image",
            "Can I remove a photo's location and camera details?",
            "Yes. Remove Metadata in Image Tools strips location, " +
                "camera and date (EXIF) details from a photo before " +
                "you share it."),
        Faq("image_pdf_order", "Image",
            "Can I change the page order in Image to PDF?",
            "Yes. In Image to PDF, drag the photos into the order " +
                "you want before saving — the PDF pages follow that " +
                "order."),

        // ---- Scanner ----
        Faq("scanner_gallery", "Scanner",
            "Can I scan a photo I already took?",
            "Yes. In Scanner, pick photos from the gallery and they " +
                "become scan pages you can crop, enhance and export " +
                "as a PDF — no camera needed."),
        Faq("scanner_saved", "Scanner", "Where is my scanned PDF saved?",
            "When you export and tap Save, the PDF goes to " +
                "Documents/Femilaa on your phone and appears in the " +
                "Files tab, ready to share."),
        Faq("scanner_quality", "Scanner", "A scanned page looks dull. Fix it?",
            "Open the page in Enhance to adjust brightness, contrast " +
                "and filters, and crop the edges straight. If a page " +
                "is blurry, retaking it in good light gives the " +
                "clearest result."),

        // ---- WhatsApp ----
        Faq("wa_files", "WhatsApp",
            "Which files can WhatsApp Optimize handle?",
            "Video, Photo and PDF. Pick a file and Femilaa prepares " +
                "a WhatsApp-ready version on your device."),
        Faq("wa_once", "WhatsApp",
            "Why does WhatsApp Optimize run only once?",
            "It works in a single pass by design — fast, with no " +
                "looping retries. When it finishes you get the result " +
                "as it is, ready to Share to WhatsApp or Save."),
        Faq("wa_share", "WhatsApp", "Can I share without saving first?",
            "Yes. On the result screen, Share to WhatsApp sends the " +
                "optimized file directly. Tap Save only if you also " +
                "want to keep a copy on your phone."),

        // ---- Files ----
        Faq("files_vs_cache", "Files",
            "What is the difference between Files and Cache?",
            "Files holds results you saved — they stay until you " +
                "delete them. Cache holds unsaved results only until " +
                "the auto-clear time (5 minutes by default), then " +
                "they are deleted."),
        Faq("files_restore", "Files", "How do I keep a cache file?",
            "Open Files → Cache before it expires, tap the file's " +
                "menu and choose Restore. It moves to your saved " +
                "Femilaa folder and no longer auto-clears."),
        Faq("files_delete", "Files", "How do I delete a saved file?",
            "In the Files tab, open the file's menu and choose " +
                "Delete. The same menu can Open, Rename, Share or " +
                "Save As a copy elsewhere.")
    )

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    private var selectedTopic: String? = null
    private var showAll = false
    private var query = ""
    private var expandedId: String? = null

    private lateinit var tilesRow: LinearLayout
    private lateinit var headingText: TextView
    private lateinit var seeAllText: TextView
    private lateinit var questionsCol: LinearLayout
    private var searchClear: View? = null
    private var searchInput: EditText? = null
    private var searchBar: View? = null
    private var searchOpen = false
    private val chevrons = mutableMapOf<String, ImageView>()

    // ------------------------------------------------------------------
    // Colours (mockup pairs, chosen at creation via AppTheme.pick)
    // ------------------------------------------------------------------

    private val pageBg get() = AppTheme.pick(Color.parseColor("#F3F5F9"), AppTheme.BG)
    private val cardBg get() = AppTheme.pick(Color.WHITE, AppTheme.SURFACE)
    private val raisedBg get() = AppTheme.pick(Color.WHITE, AppTheme.SURFACE_NEUTRAL)
    private val borderColor get() = AppTheme.pick(Color.parseColor("#E1E7F0"), AppTheme.BORDER)
    private val textColor get() = AppTheme.pick(Color.parseColor("#111827"), AppTheme.TEXT)
    private val secondaryColor get() = AppTheme.pick(Color.parseColor("#5B6472"), AppTheme.SECONDARY)
    private val answerBg get() = AppTheme.pick(Color.parseColor("#DFF2EA"), Color.parseColor("#12332A"))
    private val accentTeal get() = AppTheme.pick(Color.parseColor("#0E7C6B"), Color.parseColor("#2FBF9B"))

    // ------------------------------------------------------------------
    // Small building helpers (exact picked colours, no remapping)
    // ------------------------------------------------------------------

    private fun tv(
        text: String, sizeSp: Float, color: Int,
        bold: Boolean = false, medium: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        typeface = when {
            bold -> Typeface.create("sans-serif", Typeface.BOLD)
            medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.create("sans-serif", Typeface.NORMAL)
        }
        letterSpacing = 0f
        includeFontPadding = true
    }

    private fun rounded(fill: Int, radiusDp: Float, stroke: Int? = null, strokeDp: Int = 1) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(fill)
            if (stroke != null) setStroke(dp(strokeDp), stroke)
        }

    private fun oval(fill: Int, stroke: Int? = null, strokeDp: Int = 0) =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (stroke != null && strokeDp > 0) setStroke(dp(strokeDp), stroke)
        }

    private fun icon(res: Int, tint: Int?, sizeDp: Int): ImageView =
        ImageView(this).apply {
            setImageResource(res)
            if (tint != null) imageTintList = ColorStateList.valueOf(tint)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    private fun matchWrap(topMarginDp: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(topMarginDp) }

    // ------------------------------------------------------------------
    // Screen
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Shell: help content above, shared bottom navigation below
        // (Profile highlighted — Help opens from Profile), exactly
        // like Files. Ancestors must not clip the raised Scanner
        // circle; the scroll content itself clips normally.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
            clipChildren = false
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(root)
        // Real system-bar insets on the root (status + navigation,
        // incl. tall 3-button bars); icon colour follows the theme.
        StatusBar.setup(this, !AppTheme.darkActive, bottomNavOwnsNavigationInset = true)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val sidePad = if (resources.configuration.screenWidthDp >= 400) 24 else 20
            setPadding(dp(sidePad), dp(6), dp(sidePad), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // Flexible spacers distribute the leftover height over the
        // full screen: lite space at the top, sections spread
        // evenly, and the "Still need help?" box sits a few steps
        // above the Scanner nav (not pushed to the very bottom).
        // They collapse to 0 when content is taller than the
        // viewport (search expanded, answer open, See all), so
        // scrolling still works exactly as before.
        fun spacer(weight: Float) = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, weight
            )
        }
        col.addView(buildHeader())
        col.addView(buildSearchBar())
        col.addView(spacer(0.3f))
        col.addView(tv("Browse by topic", 16f, textColor, bold = true).apply {
            layoutParams = matchWrap(14)
        })
        tilesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap(10)
        }
        col.addView(tilesRow)
        col.addView(spacer(0.7f))
        col.addView(buildHeadingRow())
        questionsCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, 20f, borderColor)
            layoutParams = matchWrap(10)
        }
        col.addView(questionsCol)
        col.addView(tv(
            "Tap a question to open its answer", 12.5f, secondaryColor
        ).apply { layoutParams = matchWrap(8) })
        col.addView(spacer(0.4f))
        col.addView(buildStillNeedHelp())
        // Fixed 20dp minimum under the box + flexible part
        // (v0.1.348): when large-font content fills the screen the
        // flexible spacer collapses to 0 and the box sat 12dp
        // above the nav, under the raised Scanner circle (20dp).
        // 20 + 12 bottom padding clears it; on a tall screen the
        // flexible share shrinks by the same 20dp, so the box
        // rests exactly where it did before.
        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(20)
            )
        })
        col.addView(spacer(0.9f))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(pageBg)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(col)
        }
        root.addView(scroll)
        root.addView(buildMainBottomNav(
            active = MainNavTab.PROFILE,
            onHome = { returnToMainTab("home") },
            onFavorites = { returnToMainTab("favorites") },
            onScanner = {
                startActivity(Intent(this, ScannerActivity::class.java))
            },
            onFiles = {
                // Files is a bottom-nav tab: open it and finish Help
                // so Back from Files lands on Main, not back here.
                startActivity(Intent(this, FilesActivity::class.java))
                finish()
            },
            onProfile = { returnToMainTab("profile") }
        ).view)

        renderTiles()
        renderQuestions()
    }

    /** Back tile + small title/subtitle + search icon tile at the
     *  top-right end (help-redesign mockup). The large search bar
     *  is gone from the page; tapping the icon expands it. */
    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrap(4)
        }
        val back = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Back"
            background = rounded(cardBg, 14f, borderColor)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { finish() }
            addView(icon(R.drawable.ic_main_chevron, textColor, 20).apply {
                rotation = 180f
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            })
        }
        row.addView(back)
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        titles.addView(tv("Help & FAQ", 20f, textColor, bold = true))
        titles.addView(tv("How can we help you today?", 12.5f, secondaryColor))
        row.addView(titles)
        row.addView(FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Search help"
            background = rounded(cardBg, 14f, borderColor)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { toggleSearch() }
            addView(icon(R.drawable.ic_main_search, textColor, 20).apply {
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            })
        })
        return row
    }

    /** Search icon tap: expand the search bar (focus + keyboard);
     *  tap again: collapse it, clear the query, hide keyboard. */
    private fun toggleSearch() {
        searchOpen = !searchOpen
        searchBar?.visibility = if (searchOpen) View.VISIBLE else View.GONE
        if (searchOpen) {
            searchInput?.requestFocus()
            searchInput?.post {
                try {
                    val imm = getSystemService(INPUT_METHOD_SERVICE)
                        as InputMethodManager
                    imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Throwable) {
                }
            }
        } else {
            if (query.isNotEmpty()) searchInput?.setText("")
            searchInput?.let { hideKeyboard(it) }
        }
    }

    /** Search bar: filters questions live as the user types. */
    private fun buildSearchBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(raisedBg, 16f, borderColor)
            setPadding(dp(16), 0, dp(8), 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)
            ).apply { topMargin = dp(12) }
        }
        bar.addView(icon(R.drawable.ic_main_search, secondaryColor, 22))
        val input = EditText(this).apply {
            hint = "Search help articles"
            textSize = 15f
            setTextColor(textColor)
            setHintTextColor(secondaryColor)
            background = null
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            ).apply { marginStart = dp(10) }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard(this)
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase().orEmpty()
                    expandedId = null
                    searchClear?.visibility =
                        if (query.isEmpty()) View.GONE else View.VISIBLE
                    renderQuestions()
                }
            })
        }
        searchInput = input
        bar.addView(input)
        val clear = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "Clear search"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { input.setText("") }
            addView(icon(R.drawable.ic_close, secondaryColor, 18).apply {
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            })
        }
        searchClear = clear
        bar.addView(clear)
        searchBar = bar
        return bar
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------
    // Topic tiles
    // ------------------------------------------------------------------

    private fun renderTiles() {
        tilesRow.removeAllViews()
        topics.forEachIndexed { index, topic ->
            val selected = topic.name == selectedTopic
            val identity = AppTheme.pick(topic.identityLight, topic.identityDark)
            val soft = AppTheme.pick(topic.softLight, topic.softDark)
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = rounded(
                    if (selected) soft else cardBg, 16f,
                    if (selected) identity else borderColor,
                    if (selected) 2 else 1
                )
                setPadding(dp(2), dp(8), dp(2), dp(6))
                // Wrap height with a 74dp minimum (v0.1.348): the
                // fixed 74dp clipped the label at large font.
                // Normal font measures exactly 74dp as before.
                minimumHeight = dp(74)
                isClickable = true
                isFocusable = true
                contentDescription = "${topic.name} questions"
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    if (index > 0) marginStart = dp(8)
                }
                setOnClickListener {
                    // Tap again to return to Popular questions.
                    selectedTopic = if (selected) null else topic.name
                    showAll = false
                    expandedId = null
                    renderTiles()
                    renderQuestions()
                }
            }
            tile.addView(FrameLayout(this).apply {
                background = rounded(if (selected) cardBg else soft, 12f)
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                addView(icon(topic.icon, identity, 24).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
                })
            })
            tile.addView(tv(topic.name, topicLabelSize(),
                if (selected) textColor else secondaryColor,
                bold = selected).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
            tilesRow.addView(tile)
        }
    }

    /**
     * Topic tile label size (v0.1.348): the normal 10sp, stepped
     * down only until the longest name ("WhatsApp") fits the tile
     * width at the user's font scale — single-line labels clipped
     * at large font. Normal font on 360dp+ stays 10sp.
     */
    private fun topicLabelSize(): Float {
        val widthDp = resources.configuration.screenWidthDp
        val sidePad = if (widthDp >= 400) 24 else 20
        val tileDp = (widthDp - sidePad * 2 - 8 * 5) / 6f
        val availPx = (tileDp - 4f) * resources.displayMetrics.density
        val paint = android.graphics.Paint().apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0f
        }
        var size = 10f
        while (size > 6.5f) {
            paint.textSize = size * resources.displayMetrics.scaledDensity
            if (paint.measureText("WhatsApp") <= availPx) break
            size -= 0.5f
        }
        return size
    }

    // ------------------------------------------------------------------
    // Questions
    // ------------------------------------------------------------------

    private fun buildHeadingRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrap(16)
        }
        headingText = tv("Popular questions", 17f, textColor, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        row.addView(headingText)
        seeAllText = tv("See all", 14f, accentTeal, bold = true).apply {
            // Never squeezed/wrapped by a large-font heading
            // (v0.1.348); the heading wraps instead.
            maxLines = 1
            isClickable = true
            isFocusable = true
            setPadding(dp(8), dp(6), dp(2), dp(6))
            setOnClickListener {
                expandedId = null
                when {
                    query.isNotEmpty() || selectedTopic != null -> {
                        // From a filter/search: See all = every question
                        // (clearing the search text too).
                        selectedTopic = null
                        showAll = true
                        renderTiles()
                        if (query.isNotEmpty()) searchInput?.setText("")
                    }
                    showAll -> showAll = false // back to Popular
                    else -> showAll = true
                }
                renderQuestions()
            }
        }
        row.addView(seeAllText)
        return row
    }

    private fun filteredFaqs(): List<Faq> {
        var list = when {
            selectedTopic != null -> faqs.filter { it.category == selectedTopic }
            showAll || query.isNotEmpty() -> faqs
            else -> faqs.filter { it.popular }
        }
        if (query.isNotEmpty()) {
            val words = query.split(Regex("\\s+")).filter { it.isNotBlank() }
            list = list.filter { faq ->
                val haystack = "${faq.question} ${faq.answer} ${faq.category}"
                    .lowercase()
                words.all { haystack.contains(it) }
            }
        }
        return list
    }

    private fun renderQuestions() {
        val list = filteredFaqs()
        headingText.text = when {
            query.isNotEmpty() -> "Search results"
            selectedTopic != null -> "$selectedTopic questions"
            showAll -> "All questions"
            else -> "Popular questions"
        }
        seeAllText.text =
            if (showAll && query.isEmpty() && selectedTopic == null)
                "Show popular" else "See all"

        // Questions are closed by default (Popular, category and
        // search alike); only a tap opens one. If the open question
        // is no longer visible, close it instead of auto-opening
        // another result.
        if (list.none { it.id == expandedId }) {
            expandedId = null
        }

        questionsCol.removeAllViews()
        chevrons.clear()
        if (list.isEmpty()) {
            questionsCol.addView(buildEmptyState())
            return
        }
        list.forEachIndexed { index, faq ->
            if (index > 0) {
                questionsCol.addView(View(this).apply {
                    setBackgroundColor(borderColor)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                    ).apply { marginStart = dp(18); marginEnd = dp(18) }
                })
            }
            questionsCol.addView(buildFaqRow(faq))
        }
    }

    private fun buildEmptyState(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(28), dp(24), dp(28))
        }
        col.addView(icon(R.drawable.ic_main_search, secondaryColor, 30))
        col.addView(tv("No matching questions", 16f, textColor, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = matchWrap(12)
        })
        col.addView(tv(
            "Try different words, pick a topic above, " +
                "or contact support below.",
            14f, secondaryColor
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = matchWrap(6)
        })
        return col
    }

    private fun buildFaqRow(faq: Faq): View {
        val expanded = faq.id == expandedId
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(13), dp(18), dp(13))
            isClickable = true
            isFocusable = true
            contentDescription = faq.question
            setOnClickListener {
                val opening = expandedId != faq.id
                expandedId = if (opening) faq.id else null
                renderQuestions()
                if (opening) {
                    // Chevron rotates right -> down on open.
                    chevrons[faq.id]?.apply {
                        rotation = 0f
                        animate().rotation(90f).setDuration(180).start()
                    }
                }
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(tv(faq.question, 15.5f, textColor, medium = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        val chevron = icon(R.drawable.ic_main_chevron, secondaryColor, 20).apply {
            rotation = if (expanded) 90f else 0f
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                .apply { marginStart = dp(10) }
        }
        chevrons[faq.id] = chevron
        header.addView(chevron)
        row.addView(header)
        if (expanded) {
            row.addView(tv(faq.answer, 14f, secondaryColor).apply {
                setLineSpacing(0f, 1.25f)
                background = rounded(answerBg, 14f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = matchWrap(12)
            })
        }
        return row
    }

    // ------------------------------------------------------------------
    // Still need help card
    // ------------------------------------------------------------------

    private fun buildStillNeedHelp(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                if (AppTheme.darkActive)
                    intArrayOf(Color.parseColor("#0A3D36"), Color.parseColor("#0B3556"))
                else
                    intArrayOf(Color.parseColor("#0B8A7A"), Color.parseColor("#0B57D0"))
            ).apply { cornerRadius = dpF(20f) }
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = matchWrap(10)
        }
        card.addView(tv("Still need help?", 18f, Color.WHITE, bold = true))
        card.addView(tv(
            "Our team replies within a day.", 14f,
            Color.argb(217, 255, 255, 255)
        ).apply { layoutParams = matchWrap(4) })

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap(12)
        }
        // Button height (v0.1.348): 46dp minimum, growing to fit
        // two lines at large font — the fixed 46dp clipped the
        // wrapped second line of "Contact support". Both buttons
        // share the computed height so they stay equal; normal
        // font computes 46dp exactly as before.
        val buttonHeight = maxOf(
            dp(46),
            (15f * resources.displayMetrics.scaledDensity /
                resources.displayMetrics.density * 1.2f * 2).toInt() + dp(8)
        )
        buttons.addView(tv("Contact support", 15f,
            Color.parseColor("#0E7C6B"), bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.WHITE, 14f)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, buttonHeight, 1f)
            setOnClickListener { showContactSupportSheet() }
        })
        buttons.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(1))
        })
        buttons.addView(tv("Request a Tool", 15f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.TRANSPARENT, 14f, Color.WHITE)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, buttonHeight, 1f)
            setOnClickListener { openRequestToolMail() }
        })
        card.addView(buttons)
        return card
    }

    // ------------------------------------------------------------------
    // Contact support bottom sheet (approved mockup; NO Cancel text —
    // swipe down / outside tap closes)
    // ------------------------------------------------------------------

    private fun showContactSupportSheet() {
        val sheetBg = cardBg
        // Custom bottom Dialog, NOT Material BottomSheetDialog: its
        // design_bottom_sheet_dialog layout inflates CoordinatorLayout
        // from XML, and R8 (no keep rule, no direct instantiation in
        // code) shipped that class abstract -> InflateException crash
        // on tap (v0.1.318 phone test). Same design/behaviour here:
        // bottom gravity, slide-up, swipe-down / outside / back close.
        val sheet = Dialog(this)
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dpF(28f), dpF(28f), dpF(28f), dpF(28f),
                    0f, 0f, 0f, 0f
                )
                setColor(sheetBg)
            }
            setPadding(dp(24), dp(4), dp(24), dp(28))
        }
        // Real navigation-bar inset as extra bottom padding, so the
        // options sit above a tall 3-button bar too.
        val baseBottom = dp(28)
        ViewCompat.setOnApplyWindowInsetsListener(col) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight,
                baseBottom + nav.bottom)
            insets
        }

        // Drag handle in a full-width touch strip: swipe down on it
        // drags the sheet; release past the threshold dismisses,
        // otherwise it snaps back (replaces BottomSheetBehavior).
        col.addView(FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24)
            )
            addView(View(this@HelpFaqActivity).apply {
                background = rounded(
                    AppTheme.pick(Color.parseColor("#D5DBE5"), Color.parseColor("#3A4656")),
                    3f
                )
                layoutParams = FrameLayout.LayoutParams(dp(44), dp(5), Gravity.CENTER)
            })
            var downY = 0f
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = event.rawY
                        col.animate().cancel()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (event.rawY - downY).coerceAtLeast(0f)
                        col.translationY = dy
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (col.translationY > dp(90)) {
                            col.animate().translationY(col.height.toFloat())
                                .setDuration(200)
                                .withEndAction { sheet.dismiss() }.start()
                        } else {
                            col.animate().translationY(0f).setDuration(200).start()
                        }
                        true
                    }
                    else -> false
                }
            }
        })

        // Headset in teal-blue gradient circle + online dot
        col.addView(FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(80))
                .apply { topMargin = dp(22) }
            addView(FrameLayout(this@HelpFaqActivity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(
                        Color.parseColor("#12B5A5"),
                        Color.parseColor("#0B6FD6")
                    )
                ).apply { shape = GradientDrawable.OVAL }
                layoutParams = FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER)
                addView(icon(R.drawable.ic_help_headset, null, 44).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
                })
            })
            addView(View(this@HelpFaqActivity).apply {
                background = oval(Color.parseColor("#22C55E"), sheetBg, 3)
                layoutParams = FrameLayout.LayoutParams(
                    dp(18), dp(18), Gravity.BOTTOM or Gravity.END
                ).apply { marginEnd = dp(2); bottomMargin = dp(2) }
            })
        })

        col.addView(tv("Contact support", 24f, textColor, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = matchWrap(18)
        })
        col.addView(tv("Choose how to reach us", 14.5f, secondaryColor).apply {
            gravity = Gravity.CENTER
            layoutParams = matchWrap(4)
        })

        // Email option
        col.addView(buildContactOption(
            title = "Email us",
            subtitle = "Reply within 1–2 days",
            chevronTint = AppTheme.pick(
                Color.parseColor("#0B57D0"), Color.parseColor("#71A4F4")),
            topMarginDp = 24
        ) {
            sheet.dismiss()
            openSupportEmail()
        }.also { row ->
            // Blue gradient tile + white envelope, inserted first.
            row.addView(FrameLayout(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(
                        Color.parseColor("#2E9BFF"),
                        Color.parseColor("#0B57D0")
                    )
                ).apply { cornerRadius = dpF(16f) }
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
                addView(icon(R.drawable.ic_help_mail, null, 30).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
                })
            }, 0)
        })

        // Telegram option (exact logo: paper plane in blue circle)
        col.addView(buildContactOption(
            title = "Telegram",
            subtitle = "Coming soon · use Email for now",
            chevronTint = AppTheme.pick(
                Color.parseColor("#128C7E"), Color.parseColor("#25D366")),
            topMarginDp = 14
        ) {
            if (TELEGRAM_USERNAME.isBlank()) {
                // Username not given yet — never invent one. Keep the
                // sheet open so Email is still one tap away.
                Toast.makeText(
                    this, "Telegram support coming soon", Toast.LENGTH_SHORT
                ).show()
            } else {
                sheet.dismiss()
                openTelegram()
            }
        }.also { row ->
            row.addView(icon(R.drawable.ic_help_telegram, null, 54), 0)
        })

        sheet.setContentView(col)
        sheet.setCanceledOnTouchOutside(true) // outside tap closes
        sheet.setCancelable(true) // system Back closes
        sheet.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setDimAmount(0.5f)
        }
        // Start below the screen, slide up on show.
        col.translationY = resources.displayMetrics.heightPixels.toFloat()
        sheet.show()
        col.post {
            col.animate().translationY(0f).setDuration(300)
                .setInterpolator(
                    android.view.animation.DecelerateInterpolator()
                ).start()
        }
    }

    /** Large option card: [icon inserted at 0] title/subtitle, chevron. */
    private fun buildContactOption(
        title: String,
        subtitle: String,
        chevronTint: Int,
        topMarginDp: Int,
        onTap: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                AppTheme.pick(Color.parseColor("#F7F9FC"), Color.parseColor("#20262F")),
                20f, borderColor
            )
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            isFocusable = true
            contentDescription = title
            layoutParams = matchWrap(topMarginDp)
            setOnClickListener { onTap() }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(16) }
        }
        texts.addView(tv(title, 18f, textColor, bold = true))
        texts.addView(tv(subtitle, 13.5f, secondaryColor).apply {
            layoutParams = matchWrap(3)
        })
        row.addView(texts)
        row.addView(FrameLayout(this).apply {
            background = oval(
                AppTheme.pick(Color.parseColor("#EEF2F7"), AppTheme.RAISED)
            )
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            addView(icon(R.drawable.ic_main_chevron, chevronTint, 18).apply {
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            })
        })
        return row
    }

    /**
     * Email compose, pre-filled but fully editable by the user before
     * sending. The body template carries ONLY the app version, phone
     * model and Android version — no IMEI, number, location or files.
     */
    private fun openSupportEmail() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .joinToString(" ")
        val body = "Hello Femilaa team,\n\n" +
            "[Describe your issue here]\n\n" +
            "—\n" +
            "App version: ${version.ifBlank { "-" }}\n" +
            "Phone: $model\n" +
            "Android: ${Build.VERSION.RELEASE}"
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, "Femilaa Support")
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this, "No mail app found on this phone", Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {
            Toast.makeText(
                this, "Could not open your mail app", Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun openTelegram() {
        val username = TELEGRAM_USERNAME.trim().removePrefix("@")
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/$username"))
            )
        } catch (_: Throwable) {
            Toast.makeText(
                this, "Could not open Telegram", Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ------------------------------------------------------------------
    // Request a Tool — mail compose to the support inbox
    // ------------------------------------------------------------------

    /**
     * Request a Tool: opens the mail app compose directly, pre-filled
     * but fully editable before sending. Body carries ONLY the app
     * version, phone model and Android version.
     */
    private fun openRequestToolMail() {
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .joinToString(" ")
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
        val body = "Tool name:\n" +
            "What it should do:\n\n" +
            "\u2014\n" +
            "App version: ${version.ifBlank { "-" }}\n" +
            "Phone: $model\n" +
            "Android: ${Build.VERSION.RELEASE}"
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, "Femilaa Tool Request")
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "No mail app found on this phone", Toast.LENGTH_SHORT)
                .show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open your mail app", Toast.LENGTH_SHORT)
                .show()
        }
    }

    // ------------------------------------------------------------------
    // Bottom-nav routing (same pattern as FilesActivity)
    // ------------------------------------------------------------------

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

    companion object {
        /** Support inbox (given by the user 2026-12-13). */
        const val SUPPORT_EMAIL = "black.ix.dev@gmail.com"

        /**
         * Telegram support username — NOT given yet, do not invent.
         * Fill this one constant (without "@") when the username is
         * ready; the Telegram row then opens https://t.me/<username>.
         * While empty, tapping Telegram shows "coming soon".
         */
        const val TELEGRAM_USERNAME = ""
    }
}
