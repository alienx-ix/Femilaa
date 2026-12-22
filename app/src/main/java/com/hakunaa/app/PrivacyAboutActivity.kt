package com.hakunaa.app

import com.femilaa.app.R

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.hakunaa.app.core.AppIconManager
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
 * Privacy & About (approved mockup privacy-licenses-pro, 2026-12-13):
 * full-screen professional page opened from Profile, replacing the
 * old plain dialog. Same bottom navigation as Profile (Profile
 * highlighted), back arrow returns to Profile underneath.
 *
 * Content is truthful to the app today:
 * - No INTERNET permission, no account, no ads, no analytics —
 *   every tool runs 100% on-device, files are never uploaded.
 * - Permissions are used only for their feature (camera for
 *   Scanner, notifications for compress progress, and — Android 9
 *   and older only — storage at save time; there is no media
 *   access permission, picking uses the system picker).
 * - Unsaved results live in the app cache and auto-clear. The
 *   saved signature, scanner drafts and crash reports are
 *   excluded from Android backup / device transfer; crash reports
 *   stay in app-private storage, auto-deleted after 7 days.
 * - Support email carries device info ONLY if the user chooses to
 *   send it (see HelpFaqActivity).
 * - Open Source Licenses lists the ACTUAL libraries declared in
 *   app/build.gradle with their real licences; tapping one expands
 *   a summary plus project / licence / source links. The FFmpeg
 *   full-GPL build (libx264/libx265) is GPL v3 — the public Femilaa
 *   repository is linked as the corresponding-source offer.
 *
 * Colours are chosen AT CREATION through [AppTheme.pick] light/dark
 * pairs sampled from the approved mockup (AppTheme rule).
 */
class PrivacyAboutActivity : AppCompatActivity() {

    // ------------------------------------------------------------------
    // Content
    // ------------------------------------------------------------------

    private data class LicenseEntry(
        val name: String,
        val meta: String,
        val initial: String,
        val badgeColor: Int,
        val summary: String,
        val links: List<Pair<String, String>>
    )

    private val apacheSummary =
        "Licensed under the Apache License, Version 2.0. You may use, " +
            "copy and distribute this software under its terms; it is " +
            "provided \"AS IS\", without warranties or conditions of " +
            "any kind. The full licence text is at the link below."

    private val licenses = listOf(
        LicenseEntry(
            name = "FFmpeg / FFmpegKit",
            meta = "GPL v3 · Video engine",
            initial = "F",
            badgeColor = Color.parseColor("#E91E63"),
            summary = "Video compression and conversion use the exact " +
                "binary dev.ffmpegkit-maintained:ffmpeg-kit-full-gpl:" +
                "8.1.9 (FFmpegKit maintained fork, packaging FFmpeg " +
                "n8.1.3 with the libx264 and libx265 encoders), " +
                "licensed under the GNU General Public License " +
                "version 3 (GPL v3). Corresponding source for the " +
                "exact binaries in this build: the Femilaa repository " +
                "(app source and build files), the FFmpegKit fork's " +
                "8.1.9 release (build scripts and patches), and the " +
                "FFmpeg project (FFmpeg n8.1.3 source) — all linked " +
                "below. Written offer: if any link is unavailable, " +
                "email black.ix.dev@gmail.com and the corresponding " +
                "source for the exact binaries in this build will be " +
                "provided; this offer is valid for at least three " +
                "years from distribution of this build.",
            links = listOf(
                "Femilaa source code" to FEMILAA_REPO_URL,
                "FFmpegKit fork 8.1.9 source" to
                    "https://github.com/ffmpegkit-maintained/ffmpeg/releases/tag/v8.1.9-lts-android",
                "FFmpeg n8.1.3 source code" to
                    "https://ffmpeg.org/releases/ffmpeg-8.1.3.tar.xz",
                "GPL v3 licence" to "https://www.gnu.org/licenses/gpl-3.0.html"
            )
        ),
        LicenseEntry(
            name = "PDFBox Android",
            meta = "Apache 2.0 · PDF tools",
            initial = "P",
            badgeColor = Color.parseColor("#0B57D0"),
            summary = "Apache PDFBox (Android port by Tom Roush) powers " +
                "the PDF tools. $apacheSummary",
            links = listOf(
                "PDFBox project" to "https://pdfbox.apache.org/",
                "Apache 2.0 licence" to "https://www.apache.org/licenses/LICENSE-2.0"
            )
        ),
        LicenseEntry(
            name = "BouncyCastle",
            meta = "MIT-style licence · PDF encryption",
            initial = "B",
            badgeColor = Color.parseColor("#2E7D32"),
            summary = "BouncyCastle (bcprov, bcpkix and bcutil) " +
                "provides the cryptography PDFBox uses for " +
                "locked PDFs. It is licensed under the Bouncy " +
                "Castle Licence, an MIT-style permissive licence: " +
                "permission is granted, free of charge, to use, " +
                "copy, modify, merge, publish, distribute, " +
                "sublicense and sell copies of the software, " +
                "provided the copyright notice and permission " +
                "notice are included in all copies or " +
                "substantial portions of it; the software is " +
                "provided \"AS IS\", without warranty of any " +
                "kind. The full licence text is at the link below.",
            links = listOf(
                "BouncyCastle project" to "https://www.bouncycastle.org/",
                "Bouncy Castle licence" to
                    "https://www.bouncycastle.org/licence.html"
            )
        ),
        LicenseEntry(
            name = "CameraX",
            meta = "Apache 2.0 · Scanner",
            initial = "C",
            badgeColor = Color.parseColor("#039BE5"),
            summary = "AndroidX CameraX provides the Scanner camera " +
                "preview and capture. $apacheSummary",
            links = listOf(
                "CameraX project" to
                    "https://developer.android.com/training/camerax",
                "Apache 2.0 licence" to "https://www.apache.org/licenses/LICENSE-2.0"
            )
        ),
        LicenseEntry(
            name = "Media3 (ExoPlayer)",
            meta = "Apache 2.0 · Video player",
            initial = "M",
            badgeColor = Color.parseColor("#7B1FA2"),
            summary = "AndroidX Media3 / ExoPlayer plays video previews " +
                "inside the app. $apacheSummary",
            links = listOf(
                "Media3 project" to
                    "https://developer.android.com/media/media3",
                "Apache 2.0 licence" to "https://www.apache.org/licenses/LICENSE-2.0"
            )
        ),
        LicenseEntry(
            name = "AndroidX Libraries",
            meta = "Apache 2.0 · App foundation",
            initial = "A",
            badgeColor = Color.parseColor("#00897B"),
            summary = "AndroidX Core, AppCompat, Activity, Fragment, " +
                "Lifecycle and RecyclerView form the app foundation. " +
                apacheSummary,
            links = listOf(
                "AndroidX project" to
                    "https://developer.android.com/jetpack/androidx",
                "Apache 2.0 licence" to "https://www.apache.org/licenses/LICENSE-2.0"
            )
        ),
        LicenseEntry(
            name = "Material Components",
            meta = "Apache 2.0 · Design components",
            initial = "M",
            badgeColor = Color.parseColor("#5E35B1"),
            summary = "Material Components for Android provides design " +
                "components such as bottom sheets. $apacheSummary",
            links = listOf(
                "Material Components project" to
                    "https://github.com/material-components/material-components-android",
                "Apache 2.0 licence" to "https://www.apache.org/licenses/LICENSE-2.0"
            )
        ),
        LicenseEntry(
            name = "Kotlin Standard Library",
            meta = "Apache 2.0 · Language runtime",
            initial = "K",
            badgeColor = Color.parseColor("#6A4CFF"),
            summary = "Femilaa is written in Kotlin and uses the Kotlin " +
                "standard library. $apacheSummary",
            links = listOf(
                "Kotlin project" to "https://kotlinlang.org/",
                "Apache 2.0 licence" to "https://www.apache.org/licenses/LICENSE-2.0"
            )
        )
    )

    private var appIconView: ImageView? = null
    private var expandedLicense: String? = null
    private lateinit var licensesCol: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var licensesScrollView: ScrollView
    private var licensesVisible = false

    // ------------------------------------------------------------------
    // Colours (mockup pairs, chosen at creation via AppTheme.pick)
    // ------------------------------------------------------------------

    private val pageBg get() = AppTheme.pick(Color.parseColor("#F3F5F9"), AppTheme.BG)
    private val cardBg get() = AppTheme.pick(Color.WHITE, AppTheme.SURFACE)
    private val borderColor get() = AppTheme.pick(Color.parseColor("#E1E7F0"), AppTheme.BORDER)
    private val textColor get() = AppTheme.pick(Color.parseColor("#111827"), AppTheme.TEXT)
    private val secondaryColor get() = AppTheme.pick(Color.parseColor("#5B6472"), AppTheme.SECONDARY)
    private val accentBlue get() = AppTheme.pick(Color.parseColor("#0B57D0"), Color.parseColor("#71A4F4"))
    private val accentTeal get() = AppTheme.pick(Color.parseColor("#0E7C6B"), Color.parseColor("#2FBF9B"))

    // ------------------------------------------------------------------
    // Small building helpers (same pattern as HelpFaqActivity)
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

    private fun oval(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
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

    private fun sectionLabel(text: String, topMarginDp: Int): TextView =
        tv(text, 12.5f, secondaryColor, bold = true).apply {
            letterSpacing = 0.08f
            layoutParams = matchWrap(topMarginDp)
        }

    private fun divider(insetDp: Int = 18): View = View(this).apply {
        setBackgroundColor(borderColor)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { marginStart = dp(insetDp); marginEnd = dp(insetDp) }
    }

    private fun cardColumn(topMarginDp: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, 20f, borderColor)
            layoutParams = matchWrap(topMarginDp)
        }

    /** Icon tile + title/subtitle row; optional chevron + tap. */
    private fun infoRow(
        iconRes: Int,
        tileLight: Int,
        tileDark: Int,
        iconTintLight: Int,
        iconTintDark: Int,
        title: String,
        subtitle: String,
        chevron: Boolean = false,
        onTap: (() -> Unit)? = null
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(15), dp(18), dp(15))
            if (onTap != null) {
                isClickable = true
                isFocusable = true
                contentDescription = title
                setOnClickListener { onTap() }
            }
        }
        row.addView(FrameLayout(this).apply {
            background = rounded(AppTheme.pick(tileLight, tileDark), 13f)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            addView(icon(iconRes,
                AppTheme.pick(iconTintLight, iconTintDark), 25).apply {
                layoutParams = FrameLayout.LayoutParams(dp(25), dp(25), Gravity.CENTER)
            })
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(15) }
        }
        texts.addView(tv(title, 16f, textColor, medium = true))
        texts.addView(tv(subtitle, 13.5f, secondaryColor).apply {
            layoutParams = matchWrap(2)
        })
        row.addView(texts)
        if (chevron) {
            row.addView(icon(R.drawable.ic_main_chevron, secondaryColor, 20).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                    .apply { marginStart = dp(10) }
            })
        }
        return row
    }

    // ------------------------------------------------------------------
    // Screen
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
        StatusBar.setup(this, !AppTheme.darkActive, bottomNavOwnsNavigationInset = true)

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val sidePad = if (resources.configuration.screenWidthDp >= 400) 24 else 20
            setPadding(dp(sidePad), dp(10), dp(sidePad), dp(20))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        col.addView(buildHeader())
        col.addView(buildAppCard(version))

        // ---- Privacy points ----
        col.addView(sectionLabel("PRIVACY", 24))
        val privacyCard = cardColumn(12)
        privacyCard.addView(infoRow(
            R.drawable.ic_privacy_upload_off,
            Color.parseColor("#E3EDFD"), Color.parseColor("#1B2A44"),
            Color.parseColor("#0B57D0"), Color.parseColor("#71A4F4"),
            "No upload",
            "Files are never sent to a server. Crash reports stay " +
                "privately on this phone and auto-delete after 7 days"
        ))
        privacyCard.addView(divider(79))
        privacyCard.addView(infoRow(
            R.drawable.ic_privacy_account_off,
            Color.parseColor("#DFF2EA"), Color.parseColor("#12332A"),
            Color.parseColor("#0E7C6B"), Color.parseColor("#2FBF9B"),
            "No account",
            "No sign-in, no tracking, no ads. Your saved signature " +
                "and scanner drafts are excluded from Android backup"
        ))
        privacyCard.addView(divider(79))
        privacyCard.addView(infoRow(
            R.drawable.ic_main_shield,
            Color.parseColor("#EDE7F6"), Color.parseColor("#2A2140"),
            Color.parseColor("#7B1FA2"), Color.parseColor("#CE93D8"),
            "Permissions",
            "Camera & notifications only when needed; storage only " +
                "on Android 9 and older, when you tap Save"
        ))
        col.addView(privacyCard)

        // ---- Links / version ----
        val linksCard = cardColumn(16)
        linksCard.addView(infoRow(
            R.drawable.ic_privacy_external,
            Color.parseColor("#E3EDFD"), Color.parseColor("#1B2A44"),
            Color.parseColor("#0B57D0"), Color.parseColor("#71A4F4"),
            "Privacy Policy",
            "Read on the web",
            chevron = true
        ) { openUrl(PRIVACY_POLICY_URL) })
        linksCard.addView(divider(79))
        linksCard.addView(infoRow(
            R.drawable.ic_privacy_doc,
            Color.parseColor("#DFF2EA"), Color.parseColor("#12332A"),
            Color.parseColor("#0E7C6B"), Color.parseColor("#2FBF9B"),
            "Open Source Licenses",
            "Libraries used in Femilaa",
            chevron = true
        ) { showLicenses() })
        linksCard.addView(divider(79))
        linksCard.addView(infoRow(
            R.drawable.ic_privacy_info,
            Color.parseColor("#FFF3D6"), Color.parseColor("#3A2E12"),
            Color.parseColor("#B26A00"), Color.parseColor("#FFC46B"),
            "Version",
            version.ifBlank { "-" }
        ))
        col.addView(linksCard)

        col.addView(tv(
            "Made with care · 100% on-device", 13f, secondaryColor
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = matchWrap(20)
        })

        scrollView = ScrollView(this).apply {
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
        root.addView(scrollView)
        licensesScrollView = buildLicensesScreen()
        root.addView(licensesScrollView)
        root.addView(buildMainBottomNav(
            active = MainNavTab.PROFILE,
            onHome = { returnToMainTab("home") },
            onFavorites = { returnToMainTab("favorites") },
            onScanner = {
                startActivity(Intent(this, ScannerActivity::class.java))
            },
            onFiles = {
                startActivity(Intent(this, FilesActivity::class.java))
                finish()
            },
            onProfile = { returnToMainTab("profile") }
        ).view)
    }

    override fun onResume() {
        super.onResume()
        // App Icon choice can change in the picker while away
        // (Later pending included): top card shows the
        // currently selected icon, same as Profile.
        appIconView?.setImageResource(
            AppIconManager.effective(this).iconRes
        )
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrap(4)
        }
        row.addView(FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Back"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(48))
            setOnClickListener { finish() }
            addView(icon(R.drawable.ic_main_chevron, textColor, 24).apply {
                rotation = 180f
                layoutParams = FrameLayout.LayoutParams(
                    dp(24), dp(24), Gravity.CENTER_VERTICAL or Gravity.START
                )
            })
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        titles.addView(tv("Privacy & About", 20f, textColor, bold = true))
        titles.addView(tv("Your files stay on your phone", 13f, secondaryColor))
        row.addView(titles)
        return row
    }

    private fun buildAppCard(version: String): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cardBg, 20f, borderColor)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = matchWrap(20)
        }
        // Selected app icon (App Icon picker choice; Later
        // pending wins, same as Profile top box) in the same
        // 62dp box the old gradient H tile occupied.
        appIconView = ImageView(this).apply {
            setImageResource(AppIconManager.effective(this@PrivacyAboutActivity).iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Femilaa app icon"
            layoutParams = LinearLayout.LayoutParams(dp(62), dp(62))
        }
        card.addView(appIconView)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(16) }
        }
        texts.addView(tv("Femilaa", 21f, textColor, bold = true))
        texts.addView(tv(
            if (version.isNotBlank()) "Version $version" else "Version",
            13.5f, secondaryColor
        ).apply { layoutParams = matchWrap(2) })
        card.addView(texts)
        card.addView(tv("100% on-device", 12f, accentTeal, bold = true).apply {
            background = rounded(
                AppTheme.pick(
                    Color.parseColor("#DFF2EA"), Color.parseColor("#12332A")
                ), 12f
            )
            setPadding(dp(10), dp(5), dp(10), dp(5))
        })
        return card
    }

    // ------------------------------------------------------------------
    // Licenses list (tap expands summary + links)
    // ------------------------------------------------------------------

    /** Licenses live INSIDE the Open Source Licenses menu row:
     *  tapping it swaps to this dedicated screen (same bottom nav),
     *  back arrow / system Back returns to Privacy & About. */
    private fun buildLicensesScreen(): ScrollView {
        val sidePad = if (resources.configuration.screenWidthDp >= 400) 24 else 20
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(sidePad), dp(10), dp(sidePad), dp(20))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // Header: back + title
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrap(4)
        }
        header.addView(FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Back"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(48))
            setOnClickListener { hideLicenses() }
            addView(icon(R.drawable.ic_main_chevron, textColor, 24).apply {
                rotation = 180f
                layoutParams = FrameLayout.LayoutParams(
                    dp(24), dp(24), Gravity.CENTER_VERTICAL or Gravity.START
                )
            })
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        titles.addView(tv("Open Source Licenses", 24f, textColor, bold = true))
        titles.addView(tv("Libraries used in Femilaa · Tap to view", 13f, secondaryColor))
        header.addView(titles)
        col.addView(header)

        licensesCol = cardColumn(20)
        col.addView(licensesCol)
        renderLicenses()

        col.addView(tv(
            "Made with care · 100% on-device", 13f, secondaryColor
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = matchWrap(20)
        })

        return ScrollView(this).apply {
            setBackgroundColor(pageBg)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            clipChildren = true
            clipToPadding = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(col)
        }
    }

    private fun showLicenses() {
        licensesVisible = true
        scrollView.visibility = View.GONE
        licensesScrollView.visibility = View.VISIBLE
        licensesScrollView.scrollTo(0, 0)
    }

    private fun hideLicenses() {
        licensesVisible = false
        licensesScrollView.visibility = View.GONE
        scrollView.visibility = View.VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (licensesVisible) hideLicenses() else super.onBackPressed()
    }

    private fun renderLicenses() {
        licensesCol.removeAllViews()
        licenses.forEachIndexed { index, entry ->
            if (index > 0) licensesCol.addView(divider(74))
            licensesCol.addView(buildLicenseRow(entry))
        }
    }

    private fun buildLicenseRow(entry: LicenseEntry): View {
        val expanded = entry.name == expandedLicense
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            isClickable = true
            isFocusable = true
            contentDescription = "${entry.name} licence"
            setOnClickListener {
                expandedLicense = if (expanded) null else entry.name
                renderLicenses()
            }
        }
        row.addView(FrameLayout(this).apply {
            background = oval(entry.badgeColor)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            addView(tv(entry.initial, 16f, Color.WHITE, bold = true).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            })
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(14) }
        }
        texts.addView(tv(entry.name, 16f, textColor, medium = true))
        texts.addView(tv(entry.meta, 13f, secondaryColor).apply {
            layoutParams = matchWrap(2)
        })
        row.addView(texts)
        row.addView(icon(R.drawable.ic_main_chevron, secondaryColor, 20).apply {
            rotation = if (expanded) 90f else 0f
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                .apply { marginStart = dp(10) }
        })
        wrap.addView(row)

        if (expanded) {
            val detail = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(72), dp(2), dp(18), dp(16))
            }
            detail.addView(tv(entry.summary, 13.5f, secondaryColor).apply {
                setLineSpacing(0f, 1.3f)
            })
            entry.links.forEach { (label, url) ->
                detail.addView(tv(label, 14f, accentBlue, bold = true).apply {
                    isClickable = true
                    isFocusable = true
                    setPadding(0, dp(10), dp(8), dp(2))
                    layoutParams = matchWrap(2)
                    setOnClickListener { openUrl(url) }
                })
            }
            wrap.addView(detail)
        }
        return wrap
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(
                this, "Could not open the link", Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ------------------------------------------------------------------
    // Bottom-nav routing (same pattern as HelpFaqActivity)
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
        /**
         * Published privacy policy page (GitHub Pages, verified
         * working 2026-12-20). The file lives in the repo at
         * docs/privacy.html.
         */
        const val PRIVACY_POLICY_URL =
            "https://alienx-ix.github.io/Femilaa/privacy.html"

        /** Public source repository (GPL corresponding-source offer). */
        const val FEMILAA_REPO_URL = "https://github.com/alienx-ix/Femilaa"
    }
}
