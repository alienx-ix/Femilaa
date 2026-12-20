package com.hakunaa.app.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.files.FilesActivity
import com.hakunaa.app.image.ImageCompressActivity
import com.hakunaa.app.image.ImageIconView
import com.hakunaa.app.pdf.PdfIconView
import com.hakunaa.app.pdf.PdfToolsActivity
import com.hakunaa.app.scanner.ScannerActivity
import com.hakunaa.app.video.VideoIconView
import com.hakunaa.app.video.VideoToolsActivity
import com.hakunaa.app.whatsapp.WhatsAppOptimizeActivity

/**
 * Main UI (Home / Favorites / Profile redesign) — shared building
 * blocks and the tool catalogue. UI ONLY: every destination below is
 * an activity that already exists; no tool behaviour lives here.
 */

/**
 * Intent extra carrying a [MainTool.id] when a Quick-pick / Favorites /
 * search tool is opened from the Main UI. The receiving activity routes
 * straight to that tool's existing entry (its file picker, then its
 * screen) instead of landing on the category menu. Category ids
 * (pdf_tools, video_tools, ...) are not routed — their menu IS the
 * destination. Navigation only; no tool behaviour reads this.
 */
const val EXTRA_OPEN_TOOL = "femilaa_open_tool"

/**
 * Boolean extra set with [EXTRA_OPEN_TOOL] when a Favorites /
 * Quick-pick / search tool is opened: the receiving category
 * activity shows that tool's EXISTING intro popup first (icon +
 * bullets + Back / Pick) instead of opening the picker directly.
 * Back from the intro finishes the category activity, returning
 * to Main (Favorites/Home); Pick runs the tool's normal entry.
 * WhatsApp / Scanner / Files carry no intro and open directly.
 */
const val EXTRA_SHOW_INTRO = "femilaa_show_intro"

/**
 * Intent extra naming the Main tab to show ("home" / "favorites" /
 * "profile") when returning to MainActivity from the Files tab's
 * bottom navigation. Navigation only.
 */
const val EXTRA_MAIN_TAB = "femilaa_main_tab"

object MainColors {
    // Theme-aware at read time (Dark Mode fix): Light returns the
    // exact original values; Dark returns the sampled Old UI Dark
    // equivalents. Getters, not vals, so a recreated screen after
    // a theme switch can never read a stale light colour.
    val text: Int get() = AppTheme.pick(Color.parseColor("#111827"), AppTheme.TEXT)
    val secondary: Int get() = AppTheme.pick(Color.parseColor("#5B6472"), AppTheme.SECONDARY)
    val grey: Int get() = AppTheme.pick(Color.parseColor("#5B6472"), AppTheme.SECONDARY)
    val border: Int get() = AppTheme.pick(Color.parseColor("#D9DEE6"), AppTheme.BORDER)
    val searchBg: Int get() = AppTheme.pick(
        Color.parseColor("#EEF2F7"), Color.parseColor("#1B2129")
    )
    // Active nav pill: dark blue-grey in Dark, with the white
    // active glyph/label on top (was white pill + invisible icon).
    val activePill: Int get() = AppTheme.pick(
        Color.parseColor("#DCE9FD"), Color.parseColor("#2A405C")
    )
    val blue: Int get() = AppTheme.pick(
        Color.parseColor("#0B57D0"), Color.parseColor("#71A4F4")
    )
    val sky = Color.parseColor("#03A9F4")
    val star = Color.parseColor("#F59E0B")
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun Context.dpF(v: Float): Float = v * resources.displayMetrics.density

/** Rounded-rect background drawable, built in code (no XML needed). */
fun roundedBg(fill: Int, radiusDp: Float, ctx: Context, stroke: Int? = null): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ctx.dpF(radiusDp)
        setColor(AppTheme.bg(fill))
        if (stroke != null) setStroke(ctx.dp(1), AppTheme.border(stroke))
    }

fun ovalBg(fill: Int, strokeColor: Int? = null, strokeDp: Int = 0, ctx: Context? = null): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(AppTheme.bg(fill))
        // Optional ring (raised Scanner circle: white ring separates
        // it from the nav hairline / content it overlaps).
        if (strokeColor != null && strokeDp > 0 && ctx != null) {
            setStroke(ctx.dp(strokeDp), AppTheme.border(strokeColor))
        }
    }

/**
 * Premium Scanner nav button face: subtle diagonal sky gradient
 * (light top-left to deep bottom-right) with a clean white ring.
 * Flat single-colour blue read as poor on the phone screenshot;
 * the gradient + ring + elevation give it a finished, raised feel
 * without any decorative clutter.
 */
fun Context.scannerButtonBg(): GradientDrawable = GradientDrawable(
    GradientDrawable.Orientation.TL_BR,
    intArrayOf(
        Color.parseColor("#4FC3F7"),
        Color.parseColor("#03A9F4"),
        Color.parseColor("#0277BD")
    )
).apply {
    shape = GradientDrawable.OVAL
    setStroke(dp(3), Color.WHITE)
}

/**
 * App-original typography, matched exactly to the tool screens:
 * Theme.Femilaa (Material3 Light) sets NO fontFamily, and tool
 * screens build TextViews in code with setTypeface(null, BOLD) /
 * default — i.e. system "sans-serif" (Roboto) regular/bold, default
 * letter spacing, default font padding. Main UI previously differed
 * three ways: Typeface.DEFAULT_BOLD, includeFontPadding=false
 * (also clipped descenders in fixed-height cards), and oversized
 * scale (28sp titles / 18sp card names vs tool 20-24 / 15-16).
 * Now identical family + padding + scale: title 24 bold, section
 * 18 bold, card name 16 bold, body 14, secondary 13, label 12-13.
 */
fun Context.textView(
    text: String, sizeSp: Float, color: Int = MainColors.text, bold: Boolean = false
): TextView = TextView(this).apply {
    this.text = text
    textSize = sizeSp
    setTextColor(AppTheme.text(color))
    typeface = Typeface.create(
        "sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL
    )
    letterSpacing = 0f
    includeFontPadding = true
}

fun Context.iconView(res: Int, tint: Int, sizeDp: Int): ImageView = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(AppTheme.tint(tint))
    scaleType = ImageView.ScaleType.FIT_CENTER
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/**
 * White card with ONE soft bubble clipped into the top-right corner
 * (mockup detail) and a thin border — or, when [waveColor] is set
 * (Favorites, user pick option 3 "Wave gradient" 2026-12-10), a
 * gradient wave along the bottom edge instead of the bubble: pale
 * tint at the left fading into the tool colour at the right.
 * [heightRatio] = height / width, so category boxes are perfect
 * squares (1.0) at any screen width and favorite cards are a
 * little taller (1.30), exactly like the mockups.
 */
open class BubbleCard(
    context: Context,
    private val bubbleColor: Int,
    private val heightRatio: Float = 1f,
    private val dashed: Boolean = false,
    // Bubble size as a fraction of card width + its opacity. Home
    // category boxes pass a smaller, softer bubble (phone-test fix
    // v0.1.287); Profile keeps the defaults.
    private val bubbleFraction: Float = 0.34f,
    private val bubbleAlpha: Int = 255,
    // Favorites wave gradient: saturated tool colour the bottom
    // wave fades into. Null keeps the corner bubble (Home/Profile
    // exactly as before).
    private val waveColor: Int? = null,
    // Adaptive height (v0.1.348): dp of the content child's own
    // top+bottom padding that may compress before the card must
    // grow past its ratio height (Home category / Profile app
    // cards pass 18; Favorites passes 0 — its top padding is the
    // star-badge clearance and must never compress).
    private val contentPaddingAllowanceDp: Int = 0
) : FrameLayout(context) {

    private val radius = context.dpF(20f)
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = bubbleColor
        alpha = bubbleAlpha
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wavePath = Path()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1f)
        color = MainColors.border // dark resolved in onDraw
        if (dashed) {
            pathEffect = android.graphics.DashPathEffect(
                floatArrayOf(context.dpF(6f), context.dpF(5f)), 0f
            )
        }
    }
    private val clipPath = Path()

    init {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = true
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // heightRatio <= 0: wrap content height (Profile row cards).
        if (heightRatio <= 0f) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        // Height is derived from the measured width — perfect square
        // (or fixed ratio) on 360dp phones and wider alike.
        // v0.1.348 adaptive: the ratio height is a MINIMUM. At large
        // system font / narrow width the text inside needs more
        // height than the ratio gives and was clipped at the card
        // bottom (category "16 tools", Favorites second name line),
        // so measure the content at the real card width and grow
        // the card to fit it. At normal font the content already
        // fits inside the ratio height, so nothing changes there.
        val w = MeasureSpec.getSize(widthMeasureSpec)
        var needed = 0
        if (w > 0) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val lp = child.layoutParams as? MarginLayoutParams
                val ml = lp?.leftMargin ?: 0
                val mr = lp?.rightMargin ?: 0
                val mt = lp?.topMargin ?: 0
                val mb = lp?.bottomMargin ?: 0
                val childW = if (lp != null && lp.width >= 0)
                    MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY)
                else MeasureSpec.makeMeasureSpec(
                    (w - paddingLeft - paddingRight - ml - mr).coerceAtLeast(0),
                    MeasureSpec.AT_MOST
                )
                val childH = if (lp != null && lp.height >= 0)
                    MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                child.measure(childW, childH)
                needed = maxOf(
                    needed,
                    child.measuredHeight + mt + mb -
                        context.dp(contentPaddingAllowanceDp)
                )
            }
        }
        val h = maxOf((w * heightRatio).toInt(), needed)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        // Card face. Dark Mode (colour only): category-tinted dark
        // face + coloured border, Old UI Dark style; light unchanged.
        val dark = com.hakunaa.app.core.AppTheme.isDark(context)
        val face = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (!dark) Color.WHITE else when {
                waveColor != null ->
                    com.hakunaa.app.core.AppTheme.mapCardFace(
                        lighten(waveColor, 0.88f)
                    )
                bubbleColor != Color.TRANSPARENT ->
                    com.hakunaa.app.core.AppTheme.mapCardFace(bubbleColor)
                else -> com.hakunaa.app.core.AppTheme.SURFACE
            }
        }
        canvas.drawRect(rect, face)
        if (dark) {
            // Bubble becomes a slightly lighter tint of the face hue;
            // border takes the category colour (wave/bubble hue).
            val hueSource = waveColor ?: bubbleColor
            if (hueSource != Color.TRANSPARENT) {
                bubblePaint.color =
                    com.hakunaa.app.core.AppTheme.mapBackground(
                        lighten(hueSource, 0.72f)
                    )
                bubblePaint.alpha = bubbleAlpha
                borderPaint.color =
                    com.hakunaa.app.core.AppTheme.mapBorder(
                        lighten(hueSource, 0.80f)
                    )
            } else {
                borderPaint.color = com.hakunaa.app.core.AppTheme.BORDER
            }
        }
        if (!dashed) {
            val wave = waveColor
            if (wave != null) {
                drawWaveGradient(canvas, wave)
            } else {
                // One soft bubble, clipped by the card corners.
                val r = width * bubbleFraction
                canvas.drawCircle(width.toFloat(), 0f, r, bubblePaint)
            }
        }
        canvas.restore()
        // Border on top so the bubble/wave never crosses it.
        val inset = borderPaint.strokeWidth / 2f
        canvas.drawRoundRect(
            RectF(inset, inset, width - inset, height - inset),
            radius, radius, borderPaint
        )
        super.onDraw(canvas)
    }

    /**
     * Favorites wave gradient (option 3): one smooth wave band
     * along the bottom edge, pale tint at the left fading into
     * the saturated tool colour at the right, clipped to the
     * card radius by the caller. The crest is capped in dp (not
     * a fraction of height) so it stays below the centred name
     * glyphs on narrow 3-column boxes too — text/icon untouched.
     */
    private fun drawWaveGradient(canvas: Canvas, color: Int) {
        val w = width.toFloat()
        val h = height.toFloat()
        // Crest (highest, left edge) 13dp above the bottom,
        // dipping to 7dp mid-card and rising to 10dp at the
        // right edge — the option-3 silhouette.
        val crestY = h - context.dpF(13f)
        val dipY = h - context.dpF(7f)
        val rightY = h - context.dpF(10f)
        wavePath.reset()
        wavePath.moveTo(0f, crestY)
        wavePath.cubicTo(
            w * 0.30f, crestY + context.dpF(1f),
            w * 0.42f, dipY,
            w * 0.62f, dipY
        )
        wavePath.cubicTo(
            w * 0.80f, dipY,
            w * 0.88f, rightY,
            w, rightY
        )
        wavePath.lineTo(w, h)
        wavePath.lineTo(0f, h)
        wavePath.close()
        // Soft professional ramp: near-white tint at the left,
        // gentle mid tint, and the category colour at the right
        // held slightly translucent so no category shouts louder
        // than the others and the name above stays calm/readable.
        val dark = com.hakunaa.app.core.AppTheme.isDark(context)
        wavePaint.shader = LinearGradient(
            0f, 0f, w, 0f,
            if (dark) intArrayOf(
                com.hakunaa.app.core.AppTheme.mapCardFace(lighten(color, 0.82f)),
                com.hakunaa.app.core.AppTheme.mapBackground(lighten(color, 0.55f)),
                withAlpha(
                    com.hakunaa.app.core.AppTheme.mapAccent(color), 215
                )
            ) else intArrayOf(
                lighten(color, 0.90f),
                lighten(color, 0.58f),
                withAlpha(color, 198)
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(wavePath, wavePaint)
        wavePaint.shader = null
    }

    /** Mix [color] toward white by [fraction] (0 = colour, 1 = white). */
    private fun lighten(color: Int, fraction: Float): Int {
        fun mix(channel: Int): Int =
            (channel + (255 - channel) * fraction).toInt().coerceIn(0, 255)
        return Color.rgb(
            mix(Color.red(color)), mix(Color.green(color)), mix(Color.blue(color))
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int = Color.argb(
        alpha, Color.red(color), Color.green(color), Color.blue(color)
    )
}

/**
 * Category colour for the Favorites wave gradient (option 3).
 *
 * Curated palette, auto-chosen per category (user 2026-12-10:
 * "Colors neeya auto va choose pani best aa panitu"). A plain
 * HSV boost of the pale tile tints made teal/green/amber read
 * far lighter than blue/pink at the same saturation/value, so
 * these are hand-balanced to one perceived-lightness band
 * (relative luminance ~0.22–0.29) and one saturation feel:
 * every box's wave carries the same visual weight, none too
 * strong or washed out, and the gradient ramp above keeps the
 * name text calm and readable.
 */
fun MainTool.waveColor(): Int = when {
    // Shared tool, amber identity (its tile is the yellow one).
    id == "image_to_pdf" -> Color.parseColor("#D97706")
    category == "PDF tool" || id == "pdf_tools" ->
        Color.parseColor("#4F83E3") // PDF blue
    category == "Video tool" || id == "video_tools" ->
        Color.parseColor("#D94F8E") // Video pink
    category == "Image tool" || id == "image_tools" ->
        Color.parseColor("#0E9F8A") // Image teal
    category == "WhatsApp" || id == "whatsapp_category" ->
        Color.parseColor("#22A35F") // WhatsApp green
    category == "Scanner" ->
        Color.parseColor("#1B9BD8") // Scanner sky
    category == "Files" ->
        Color.parseColor("#5B82A6") // Files steel blue
    else -> {
        // Unknown future tool: keep its tile hue at the same
        // soft saturation/value as the curated set.
        val hsv = FloatArray(3)
        Color.colorToHSV(tileBg, hsv)
        hsv[1] = 0.55f
        hsv[2] = 0.82f
        Color.HSVToColor(hsv)
    }
}

/** Small grey chevron for a card's top-right corner (~11dp glyph). */
fun Context.chevron(): ImageView = iconView(
    R.drawable.ic_main_chevron, Color.parseColor("#9AA3B2"), 16
).apply {
    layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP or Gravity.END).apply {
        topMargin = dp(10)
        marginEnd = dp(8)
    }
}

/** Which original icon a catalogue tool shows. */
enum class ToolIcon {
    PDF_SMART, PDF_LOSSLESS, PDF_MERGE, PDF_SPLIT, PDF_ORGANIZE, PDF_SIGN,
    PDF_PAGE_NO, PDF_LOCK, PDF_REPAIR, PDF_JPG, PDF_ROTATE, PDF_IMG,
    PDF_DELETE, PDF_WATERMARK, PDF_EXTRACT, PDF_RESIZE,
    VID_QUICK, VID_SMART, VID_MULTI, VID_ADVANCED, VID_CONVERT, VID_ROTATE,
    VID_AUDIO, VID_CUTTER, VID_THUMB, VID_CROP,
    IMG_SMART, IMG_GOVT, IMG_CROP, IMG_RESIZE, IMG_SOCIAL, IMG_CONVERT,
    IMG_COLOR, IMG_DP, IMG_META,
    CAT_PDF, CAT_VIDEO, CAT_IMAGE, CAT_WHATSAPP, SCANNER, FILES
}

/**
 * One catalogue entry. [category] is the user-facing group label
 * ("PDF tool" / "Video tool" / "Image tool" / "WhatsApp" /
 * "Scanner" / "Files" / "Category"); [keywords] carries synonyms
 * and related words for smart search; [rank] is a popularity prior
 * (lower = shown first on ties). [direct] = tapping opens the tool
 * itself (its picker/screen) via EXTRA_OPEN_TOOL routing; category
 * entries open their menu, which IS their destination.
 */
data class MainTool(
    val id: String,
    val name: String,
    val icon: ToolIcon,
    val tileBg: Int,
    val bubble: Int,
    val destination: Class<out Activity>,
    val category: String = "Tool",
    val keywords: String = "",
    val rank: Int = 50,
    val direct: Boolean = true
)

/**
 * EVERY tool in the app — PDF 16, Video 10, Image 10 (Image to PDF
 * shared with PDF), WhatsApp Optimize, Scanner, Files — plus the 4
 * category entries the Home boxes point at. Every destination and
 * every direct-open entry already exists in the app; receivers route
 * EXTRA_OPEN_TOOL to the same entry their menu card runs. Legacy ids
 * (compress_pdf / merge_pdf / compress_image / compress_video /
 * image_to_pdf) are kept so existing Favorites pins keep working.
 */
object ToolCatalogue {
    private fun pdf(
        id: String, name: String, icon: ToolIcon, rank: Int, keywords: String
    ) = MainTool(id, name, icon,
        Color.parseColor("#E3EDFD"), Color.parseColor("#EDF3FE"),
        PdfToolsActivity::class.java, "PDF tool", keywords, rank)

    private fun video(
        id: String, name: String, icon: ToolIcon, rank: Int, keywords: String
    ) = MainTool(id, name, icon,
        Color.parseColor("#FCE4F1"), Color.parseColor("#FDEBF4"),
        VideoToolsActivity::class.java, "Video tool", keywords, rank)

    private fun image(
        id: String, name: String, icon: ToolIcon, rank: Int, keywords: String
    ) = MainTool(id, name, icon,
        Color.parseColor("#DFF3F1"), Color.parseColor("#E8F6F4"),
        ImageCompressActivity::class.java, "Image tool", keywords, rank)

    val tools: List<MainTool> = listOf(
        // ---- PDF tools (16, menu order) ----
        pdf("compress_pdf", "Smart Compress", ToolIcon.PDF_SMART, 1,
            "compress pdf shrink reduce size smaller smart best quality levels custom target kb"),
        pdf("pdf_lossless", "Lossless Compress", ToolIcon.PDF_LOSSLESS, 14,
            "lossless compress pdf no quality loss shrink reduce size"),
        pdf("merge_pdf", "Merge PDF", ToolIcon.PDF_MERGE, 2,
            "merge pdf join combine combine pdfs one file"),
        pdf("split_pdf", "Split PDF", ToolIcon.PDF_SPLIT, 12,
            "split pdf cut separate pages extract pages range"),
        pdf("organize_pdf", "Organize PDF", ToolIcon.PDF_ORGANIZE, 18,
            "organize organise reorder pages arrange move delete duplicate pdf"),
        pdf("sign_pdf", "Sign PDF", ToolIcon.PDF_SIGN, 10,
            "sign pdf signature draw autograph esign"),
        pdf("page_numbers", "Page Numbers", ToolIcon.PDF_PAGE_NO, 22,
            "page numbers numbering add numbers pdf footer"),
        pdf("protect_unlock", "Protect / Unlock", ToolIcon.PDF_LOCK, 16,
            "protect unlock lock password secure encrypt decrypt pdf"),
        pdf("repair_pdf", "Repair PDF", ToolIcon.PDF_REPAIR, 26,
            "repair fix broken corrupt damaged pdf recover"),
        pdf("pdf_to_jpg", "PDF to JPG", ToolIcon.PDF_JPG, 20,
            "pdf to jpg jpeg image photo convert pages pictures"),
        pdf("rotate_pdf", "Rotate PDF", ToolIcon.PDF_ROTATE, 24,
            "rotate pdf turn pages orientation flip"),
        MainTool("image_to_pdf", "Image to PDF", ToolIcon.PDF_IMG,
            Color.parseColor("#FFF6DB"), Color.parseColor("#FFF8E1"),
            // Routed via the PDF menu activity so its existing
            // Image to PDF intro popup shows first (Pick then
            // launches ImageToPdfActivity, blue theme).
            PdfToolsActivity::class.java, "PDF tool",
            "image to pdf photo to pdf jpg to pdf pictures convert make pdf", 5),
        pdf("delete_pages", "Delete Pages", ToolIcon.PDF_DELETE, 28,
            "delete remove pages pdf erase"),
        pdf("watermark_pdf", "Watermark", ToolIcon.PDF_WATERMARK, 30,
            "watermark stamp text confidential pdf mark"),
        pdf("extract_images", "Extract Images", ToolIcon.PDF_EXTRACT, 32,
            "extract images photos pictures from pdf save"),
        pdf("resize_pages", "Resize Pages", ToolIcon.PDF_RESIZE, 34,
            "resize pages pdf a4 letter page size change"),
        // ---- Video tools (10, menu order) ----
        video("compress_video", "Quick Compress", ToolIcon.VID_QUICK, 3,
            "compress video quick shrink reduce size smaller quality mp4"),
        video("video_smart", "Smart Compress", ToolIcon.VID_SMART, 8,
            "smart compress video auto best size shrink reduce"),
        video("video_multi", "Multi Compress", ToolIcon.VID_MULTI, 15,
            "multi compress video many batch multiple bulk shrink"),
        video("video_advanced", "Advanced Compress", ToolIcon.VID_ADVANCED, 9,
            "advanced compress video manual crf bitrate two pass preset denoise sharpen control"),
        video("video_convert", "Convert Video", ToolIcon.VID_CONVERT, 13,
            "convert video format mp4 mkv mov webm avi wmv flv gif 3gp"),
        video("video_rotate", "Rotate Video", ToolIcon.VID_ROTATE, 21,
            "rotate video turn flip orientation 90 180"),
        video("video_audio", "Video to Audio", ToolIcon.VID_AUDIO, 11,
            "video to audio mp3 extract audio music song m4a wav"),
        video("video_cutter", "Video Cutter", ToolIcon.VID_CUTTER, 17,
            "video cutter cut trim clip split shorten"),
        video("video_thumb", "Custom Thumbnail", ToolIcon.VID_THUMB, 27,
            "custom thumbnail cover poster frame video image"),
        video("video_crop", "Video Crop", ToolIcon.VID_CROP, 23,
            "video crop frame aspect ratio 16 9 square"),
        // ---- Image tools (10, menu order; Image to PDF above) ----
        image("compress_image", "Smart Compress", ToolIcon.IMG_SMART, 4,
            "smart compress image photo picture shrink reduce size best levels"),
        image("image_govt_form", "Govt Form Resize", ToolIcon.IMG_GOVT, 6,
            "govt government form resize photo signature sign exam exact px cm mm kb passport"),
        image("image_crop", "Crop Image", ToolIcon.IMG_CROP, 19,
            "crop image photo cut trim frame"),
        image("image_resize", "Resize Image", ToolIcon.IMG_RESIZE, 25,
            "resize image photo resolution dimensions width height scale"),
        image("image_social", "Social Media Crop", ToolIcon.IMG_SOCIAL, 29,
            "social media crop instagram whatsapp status dp ratio square story"),
        image("image_convert", "Convert Image", ToolIcon.IMG_CONVERT, 31,
            "convert image format png jpg jpeg webp photo"),
        image("image_color", "Color Correction", ToolIcon.IMG_COLOR, 33,
            "color colour correction adjust brightness contrast filter edit photo enhance"),
        image("image_dp", "DP Crop", ToolIcon.IMG_DP, 35,
            "dp crop profile picture circle square whatsapp dp"),
        image("image_metadata", "Remove Metadata", ToolIcon.IMG_META, 36,
            "remove metadata exif location gps strip photo privacy"),
        // ---- WhatsApp / Scanner / Files ----
        MainTool("whatsapp", "WhatsApp Optimize", ToolIcon.CAT_WHATSAPP,
            Color.parseColor("#E1F3E6"), Color.parseColor("#EAF6EE"),
            WhatsAppOptimizeActivity::class.java, "WhatsApp",
            "whatsapp optimize optimise shrink send status video photo pdf limit", 7),
        MainTool("scanner", "Scanner", ToolIcon.SCANNER,
            Color.parseColor("#E0F3FD"), Color.parseColor("#EAF6FE"),
            ScannerActivity::class.java, "Scanner",
            "scanner scan document camera page book pdf capture", 7),
        MainTool("files", "Files", ToolIcon.FILES,
            Color.parseColor("#E8EEF7"), Color.parseColor("#EFF4FA"),
            FilesActivity::class.java, "Files",
            "files cache saved downloads storage open", 40),
        // ---- Categories (Home boxes; menu is the destination) ----
        MainTool("pdf_tools", "PDF Tools", ToolIcon.CAT_PDF,
            Color.parseColor("#E3EDFD"), Color.parseColor("#EDF3FE"),
            PdfToolsActivity::class.java, "Category", "pdf tools all", 60, direct = false),
        MainTool("video_tools", "Video Tools", ToolIcon.CAT_VIDEO,
            Color.parseColor("#FCE4F1"), Color.parseColor("#FDEBF4"),
            VideoToolsActivity::class.java, "Category", "video tools all", 61, direct = false),
        MainTool("image_tools", "Image Tools", ToolIcon.CAT_IMAGE,
            Color.parseColor("#DFF3F1"), Color.parseColor("#E8F6F4"),
            ImageCompressActivity::class.java, "Category", "image tools all photo", 62, direct = false),
        MainTool("whatsapp_category", "WhatsApp Optimize", ToolIcon.CAT_WHATSAPP,
            Color.parseColor("#E1F3E6"), Color.parseColor("#EAF6EE"),
            WhatsAppOptimizeActivity::class.java, "Category", "whatsapp", 63, direct = false)
    )

    fun byId(id: String): MainTool? = tools.firstOrNull { it.id == id }

    /** Real tools only (no category entries) — search + favorites. */
    val searchable: List<MainTool> get() = tools.filter { it.direct }

    fun toolsInCategory(category: String): List<MainTool> {
        val inCategory = searchable.filter { it.category == category }
        // Image to PDF lives in both menus (PDF + Image), so it
        // lists under both categories in the favorites picker.
        return if (category == "Image tool")
            inCategory + listOfNotNull(byId("image_to_pdf"))
        else inCategory
    }

    /** The 5 Quick-pick tools, in mockup order. 5th = Convert
     * Video (user pick 2026-12-10): pink shade tile (video tileBg
     * #FCE4F1) with the BLUE convert icon (VideoIconView CONVERT
     * gradient #42A5F5 -> #1565C0), variant 2. */
    val quickPick: List<MainTool> = listOf(
        "compress_pdf", "merge_pdf", "image_govt_form", "compress_image", "compress_video"
    ).mapNotNull { byId(it) }
}

/**
 * Smart tool search: understands what the user MEANS, not just exact
 * names — many tools share words ("Smart Compress" exists for PDF,
 * Video and Image), so ranking uses every query word, the tool's
 * category, synonyms and a popularity prior:
 *   "advanced"       -> Advanced Compress (Video) first
 *   "image compress" -> Image Smart Compress, Compress Image, ...
 *   "compress"       -> every compress tool, most used first
 *   "join pdf"       -> Merge PDF (synonym)
 * Partial words and small typos still match ("comp", "compres").
 */
object ToolSearch {
    private val synonyms = mapOf(
        "join" to listOf("merge", "combine"),
        "combine" to listOf("merge", "join"),
        "shrink" to listOf("compress", "reduce", "smaller"),
        "reduce" to listOf("compress", "shrink"),
        "smaller" to listOf("compress"),
        "photo" to listOf("image", "picture"),
        "picture" to listOf("image", "photo"),
        "pic" to listOf("image", "photo"),
        "song" to listOf("audio", "mp3"),
        "music" to listOf("audio", "mp3"),
        "password" to listOf("lock", "protect", "unlock"),
        "lock" to listOf("protect", "password"),
        "cut" to listOf("cutter", "split", "trim", "crop"),
        "trim" to listOf("cutter", "cut"),
        "scan" to listOf("scanner", "document"),
        "signature" to listOf("sign"),
        "autograph" to listOf("sign"),
        "wa" to listOf("whatsapp"),
        "dp" to listOf("profile", "crop"),
        "exif" to listOf("metadata", "location"),
        "gps" to listOf("metadata", "location"),
        "fix" to listOf("repair"),
        "broken" to listOf("repair"),
        "batch" to listOf("multi"),
        "many" to listOf("multi"),
        "manual" to listOf("advanced"),
        "crf" to listOf("advanced"),
        "thumbnail" to listOf("thumb", "cover"),
        "cover" to listOf("thumbnail", "thumb")
    )

    private fun words(text: String): List<String> =
        text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }

    /** Edit distance, capped — for typo tolerance on longer words. */
    private fun editDistance(a: String, b: String): Int {
        if (kotlin.math.abs(a.length - b.length) > 2) return 99
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(
                    prev[j] + 1, cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
            prev = cur
        }
        return prev[b.length]
    }

    /** How well one query word matches one tool word (0 = no match). */
    private fun wordScore(query: String, word: String): Int = when {
        query == word -> 100
        word.startsWith(query) && query.length >= 2 -> 70
        query.startsWith(word) && word.length >= 3 -> 55
        query.length >= 5 && query.first() == word.first() &&
            editDistance(query, word) <= 1 -> 45
        query.length >= 7 && query.first() == word.first() &&
            kotlin.math.abs(query.length - word.length) <= 1 &&
            editDistance(query, word) <= 2 -> 30
        else -> 0
    }

    private fun score(tool: MainTool, queryWords: List<String>, rawQuery: String): Int {
        val nameWords = words(tool.name)
        val categoryWords = words(tool.category)
        val keywordWords = words(tool.keywords)
        var total = 0
        var matched = 0
        for (q in queryWords) {
            val expanded = listOf(q) + (synonyms[q] ?: emptyList())
            var best = 0
            for (e in expanded) {
                val synonymPenalty = if (e == q) 0 else 12
                for (w in nameWords) best = maxOf(best, wordScore(e, w) * 3 - synonymPenalty)
                for (w in categoryWords) best = maxOf(best, wordScore(e, w) * 2 - synonymPenalty)
                for (w in keywordWords) best = maxOf(best, wordScore(e, w) - synonymPenalty)
            }
            if (best > 0) matched++
            total += best
        }
        if (matched == 0) return 0
        // Every query word understood beats a partial understanding:
        // "image compress" must not rank PDF Smart Compress above
        // the image tools just because "compress" matches strongly.
        if (matched < queryWords.size) total = total * matched / queryWords.size / 2
        // Exact / prefix full-name match wins outright for a
        // multi-word query ("image to pdf"); a single common word
        // ("compress") must not let one exact-named tool bury the
        // flagship Smart/Quick tools the user most likely wants.
        val name = tool.name.lowercase()
        val multiWord = rawQuery.contains(' ')
        if (name == rawQuery) total += if (multiWord) 600 else 120
        else if (name.startsWith(rawQuery)) total += if (multiWord) 250 else 60
        else if (name.contains(rawQuery)) total += if (multiWord) 120 else 40
        // Popularity prior: flagship tools surface first among
        // similarly-related matches.
        total += (50 - tool.rank) * 2
        return total
    }

    /**
     * Top [limit] related tools for [query], best first; popularity
     * breaks ties. Empty query -> most-used tools (dropdown
     * suggestions). Only real tools, never category entries.
     */
    fun search(query: String, limit: Int = 5): List<MainTool> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            return ToolCatalogue.searchable.sortedBy { it.rank }.take(limit)
        }
        val queryWords = words(q)
        if (queryWords.isEmpty()) return emptyList()
        val ranked = ToolCatalogue.searchable
            .map { it to score(it, queryWords, q) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<MainTool, Int>> { it.second }
                .thenBy { it.first.rank })
            .map { it.first }
        if (ranked.size >= 3 || ranked.isEmpty()) return ranked.take(limit)
        // Fewer than 3 real matches (e.g. "advanced" -> one tool):
        // fill with the top match's category siblings, most used
        // first, so the dropdown still offers 3 related tools
        // instead of one lonely row.
        val siblings = ToolCatalogue.toolsInCategory(ranked.first().category)
            .filter { it.id !in ranked.map { r -> r.id } }
            .sortedBy { it.rank }
        return (ranked + siblings).take(minOf(limit, 3))
    }
}

/**
 * The tool's ORIGINAL icon view (PdfIconView / ImageIconView /
 * VideoIconView code-drawn icons, or the existing vector drawables
 * for categories / scanner / files), sized [sizeDp] square.
 */
fun Context.toolIconView(tool: MainTool, sizeDp: Int): View {
    val view: View = when (tool.icon) {
        ToolIcon.PDF_SMART -> PdfIconView(this).apply { kind = PdfIconView.Kind.SMART }
        ToolIcon.PDF_LOSSLESS -> PdfIconView(this).apply { kind = PdfIconView.Kind.LOSSLESS }
        ToolIcon.PDF_MERGE -> PdfIconView(this).apply { kind = PdfIconView.Kind.MERGE }
        ToolIcon.PDF_SPLIT -> PdfIconView(this).apply { kind = PdfIconView.Kind.SPLIT }
        ToolIcon.PDF_ORGANIZE -> PdfIconView(this).apply { kind = PdfIconView.Kind.ORGANIZE }
        ToolIcon.PDF_SIGN -> PdfIconView(this).apply { kind = PdfIconView.Kind.SIGN }
        ToolIcon.PDF_PAGE_NO -> PdfIconView(this).apply { kind = PdfIconView.Kind.PAGE_NO }
        ToolIcon.PDF_LOCK -> PdfIconView(this).apply { kind = PdfIconView.Kind.LOCK }
        ToolIcon.PDF_REPAIR -> PdfIconView(this).apply { kind = PdfIconView.Kind.REPAIR }
        ToolIcon.PDF_JPG -> PdfIconView(this).apply { kind = PdfIconView.Kind.JPG }
        ToolIcon.PDF_ROTATE -> PdfIconView(this).apply { kind = PdfIconView.Kind.ROTATE }
        ToolIcon.PDF_IMG -> PdfIconView(this).apply { kind = PdfIconView.Kind.IMG_PDF }
        ToolIcon.PDF_DELETE -> PdfIconView(this).apply { kind = PdfIconView.Kind.DELETE_PAGES }
        ToolIcon.PDF_WATERMARK -> PdfIconView(this).apply { kind = PdfIconView.Kind.WATERMARK }
        ToolIcon.PDF_EXTRACT -> PdfIconView(this).apply { kind = PdfIconView.Kind.IMG_EXTRACT }
        ToolIcon.PDF_RESIZE -> PdfIconView(this).apply { kind = PdfIconView.Kind.RESIZE }
        ToolIcon.VID_QUICK -> VideoIconView(this).apply { kind = VideoIconView.Kind.QUICK }
        ToolIcon.VID_SMART -> VideoIconView(this).apply { kind = VideoIconView.Kind.SMART }
        ToolIcon.VID_MULTI -> VideoIconView(this).apply { kind = VideoIconView.Kind.MULTI }
        ToolIcon.VID_ADVANCED -> VideoIconView(this).apply { kind = VideoIconView.Kind.ADVANCED }
        ToolIcon.VID_CONVERT -> VideoIconView(this).apply { kind = VideoIconView.Kind.CONVERT }
        ToolIcon.VID_ROTATE -> VideoIconView(this).apply { kind = VideoIconView.Kind.ROTATE }
        ToolIcon.VID_AUDIO -> VideoIconView(this).apply { kind = VideoIconView.Kind.AUDIO }
        ToolIcon.VID_CUTTER -> VideoIconView(this).apply { kind = VideoIconView.Kind.CUTTER }
        ToolIcon.VID_THUMB -> VideoIconView(this).apply { kind = VideoIconView.Kind.THUMB }
        ToolIcon.VID_CROP -> VideoIconView(this).apply { kind = VideoIconView.Kind.CROP }
        ToolIcon.IMG_SMART -> ImageIconView(this).apply { kind = ImageIconView.Kind.SMART }
        ToolIcon.IMG_GOVT -> ImageIconView(this).apply { kind = ImageIconView.Kind.GOVT }
        ToolIcon.IMG_CROP -> ImageIconView(this).apply { kind = ImageIconView.Kind.CROP }
        ToolIcon.IMG_RESIZE -> ImageIconView(this).apply { kind = ImageIconView.Kind.RESIZE }
        ToolIcon.IMG_SOCIAL -> ImageIconView(this).apply { kind = ImageIconView.Kind.SOCIAL }
        ToolIcon.IMG_CONVERT -> ImageIconView(this).apply { kind = ImageIconView.Kind.CONVERT }
        ToolIcon.IMG_COLOR -> ImageIconView(this).apply { kind = ImageIconView.Kind.COLOR }
        ToolIcon.IMG_DP -> ImageIconView(this).apply { kind = ImageIconView.Kind.DP }
        ToolIcon.IMG_META -> ImageIconView(this).apply { kind = ImageIconView.Kind.META }
        ToolIcon.CAT_PDF -> iconView(R.drawable.ic_pdf, MainColors.blue, sizeDp)
        ToolIcon.CAT_VIDEO -> iconView(R.drawable.ic_video, Color.parseColor("#E91E63"), sizeDp)
        ToolIcon.CAT_IMAGE -> iconView(R.drawable.ic_image, Color.parseColor("#009688"), sizeDp)
        ToolIcon.CAT_WHATSAPP -> iconView(R.drawable.ic_whatsapp, Color.parseColor("#128C7E"), sizeDp)
        ToolIcon.SCANNER -> iconView(R.drawable.ic_main_scanner, MainColors.sky, sizeDp)
        ToolIcon.FILES -> iconView(R.drawable.ic_folder, Color.parseColor("#5B6472"), sizeDp)
    }
    view.layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER)
    return view
}

/** Tint tile (rounded square) holding the tool's original icon. */
fun Context.toolTile(tool: MainTool, tileDp: Int, iconDp: Int, radiusDp: Float = 16f): FrameLayout =
    FrameLayout(this).apply {
        background = roundedBg(tool.tileBg, radiusDp, this@toolTile)
        layoutParams = LinearLayout.LayoutParams(dp(tileDp), dp(tileDp))
        addView(toolIconView(tool, iconDp))
    }


// ----------------------------------------------------------------------
// Shared bottom navigation (Main tabs + Files). ONE builder so the bar
// is pixel-identical on every tab screen — Files is a separate
// activity, and building its bar separately is how it ended up with
// NO bottom navigation at all (user phone test 2026-12-09).
// ----------------------------------------------------------------------

enum class MainNavTab { HOME, FAVORITES, FILES, PROFILE }

/** The built bar plus a way to move the active highlight. */
class MainBottomNav(
    val view: View,
    val setActive: (MainNavTab) -> Unit
)

/**
 * Bottom nav: Home / Favorites / Scanner (raised sky-blue circle,
 * centre) / Files / Profile. [active] starts highlighted; the owner
 * routes taps through the callbacks (Main switches pages in place,
 * Files returns to Main with EXTRA_MAIN_TAB). Scanner is an action,
 * never an active state — it opens the existing Scanner activity.
 */
fun Context.buildMainBottomNav(
    active: MainNavTab,
    onHome: () -> Unit,
    onFavorites: () -> Unit,
    onScanner: () -> Unit,
    onFiles: () -> Unit,
    onProfile: () -> Unit
): MainBottomNav {
    val items = mutableMapOf<MainNavTab, Pair<FrameLayout, TextView>>()

    // Always FILLED icons, never outline (user correction
    // 2026-12-09: "Outline yae vendam. Epayu filled ok").
    // Active state is shown by pill + bold label + dark colour;
    // inactive tabs keep the same filled glyph in grey.
    val navIcons = mapOf(
        MainNavTab.HOME to R.drawable.ic_main_home,
        MainNavTab.FAVORITES to R.drawable.ic_main_star,
        MainNavTab.FILES to R.drawable.ic_main_folder,
        MainNavTab.PROFILE to R.drawable.ic_main_person
    )

    // Adaptive label size (v0.1.348): one uniform size for every
    // nav label, stepped down only until the longest label
    // ("Favorites", bold when active) fits its cell at the user's
    // font scale — at large font it wrapped to 2 lines and
    // clipped inside the fixed 68dp bar. Normal font stays 12sp.
    val navLabelSize: Float = run {
        val cellDp = resources.configuration.screenWidthDp / 5f
        val availPx = (cellDp - 4f) * resources.displayMetrics.density
        val paint = Paint().apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0f
        }
        var size = 12f
        while (size > 8f) {
            paint.textSize = size * resources.displayMetrics.scaledDensity
            if (paint.measureText("Favorites") <= availPx) break
            size -= 0.5f
        }
        size
    }

    fun navItem(
        tabKey: MainNavTab, label: String, onTap: () -> Unit
    ): LinearLayout {
        val icon = navIcons.getValue(tabKey)
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onTap() }
        }
        val pill = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(30))
        }
        pill.addView(iconView(icon, MainColors.grey, 24).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        })
        cell.addView(pill)
        val labelView = textView(label, navLabelSize, MainColors.grey).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        }
        cell.addView(labelView)
        items[tabKey] = pill to labelView
        return cell
    }

    fun scannerItem(): LinearLayout {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onScanner() }
        }
        cell.addView(FrameLayout(this).apply {
            // Premium face: diagonal sky gradient + white ring +
            // soft elevation (flat blue read as poor on device).
            // Icon glyph unchanged pending the user's pick.
            background = scannerButtonBg()
            elevation = dp(8).toFloat()
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(60)).apply {
                topMargin = -dp(20)
            }
            addView(iconView(R.drawable.ic_main_scanner, Color.WHITE, 32).apply {
                layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
            })
        })
        // Contrast (audit): #0277BD on the Dark nav surface
        // #171C22 was 3.57:1; the Dark label lightens (same hue)
        // to #268BC7 = 4.57:1. Light keeps #0277BD (4.80:1).
        cell.addView(
            textView(
                "Scanner", navLabelSize,
                AppTheme.pick(
                    Color.parseColor("#0277BD"), Color.parseColor("#268BC7")
                ),
                bold = true
            ).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
        )
        return cell
    }

    // Solid opaque bar (v0.1.349): Light pure white / Dark
    // surface, never translucent. The bar also OWNS the real
    // navigation-bar bottom inset: its height grows by exactly
    // that inset and the inset becomes bottom padding, so the
    // solid background runs through the system navigation
    // area (thin gesture bar, tall 3-button bar) while the
    // icons/labels stay in the top 68dp; hidden navigation
    // reports inset 0, so the bar is exactly 68dp with no dead
    // gap and no overlap. Host roots therefore take no bottom
    // inset padding (StatusBar bottomNavOwnsNavigationInset).
    val navColor = AppTheme.pick(Color.WHITE, AppTheme.SURFACE)
    val nav = FrameLayout(this).apply {
        setBackgroundColor(navColor)
        clipChildren = false
        clipToPadding = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(68)
        )
    }
    ViewCompat.setOnApplyWindowInsetsListener(nav) { view, insets ->
        val bottomInset = insets.getInsets(
            WindowInsetsCompat.Type.navigationBars() or
                WindowInsetsCompat.Type.displayCutout()
        ).bottom
        view.setPadding(0, 0, 0, bottomInset)
        val lp = view.layoutParams
        val wanted = dp(68) + bottomInset
        if (lp.height != wanted) {
            lp.height = wanted
            view.layoutParams = lp
        }
        insets
    }
    if (nav.isAttachedToWindow) {
        ViewCompat.requestApplyInsets(nav)
    } else {
        nav.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    ViewCompat.requestApplyInsets(v)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            }
        )
    }
    // System navigation area matches the solid bar: same
    // colour, no system contrast scrim over it, and system
    // icons dark on the Light bar / light on the Dark bar.
    (this as? Activity)?.window?.let { window ->
        @Suppress("DEPRECATION")
        window.navigationBarColor = navColor
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowInsetsControllerCompat(window, window.decorView)
            .isAppearanceLightNavigationBars = !AppTheme.darkActive
    }
    // Hairline top border.
    nav.addView(View(this).apply {
        setBackgroundColor(AppTheme.border(Color.parseColor("#E8ECF2")))
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1), Gravity.TOP
        )
    })
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        clipChildren = false
        clipToPadding = false
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
    }
    row.addView(navItem(MainNavTab.HOME, "Home", onHome))
    row.addView(navItem(MainNavTab.FAVORITES, "Favorites", onFavorites))
    row.addView(scannerItem())
    row.addView(navItem(MainNavTab.FILES, "Files", onFiles))
    row.addView(navItem(MainNavTab.PROFILE, "Profile", onProfile))
    nav.addView(row)

    fun setActive(activeTab: MainNavTab) {
        for ((t, views) in items) {
            val isActive = t == activeTab
            views.first.background =
                if (isActive) roundedBg(MainColors.activePill, 15f, this) else null
            val icon = views.first.getChildAt(0) as? ImageView
            // Glyph never changes (always filled) — only tint.
            icon?.imageTintList = ColorStateList.valueOf(
                AppTheme.tint(if (isActive) MainColors.text else MainColors.grey)
            )
            views.second.setTextColor(if (isActive) MainColors.text else MainColors.grey)
            views.second.typeface =
                Typeface.create("sans-serif", if (isActive) Typeface.BOLD else Typeface.NORMAL)
        }
    }
    setActive(active)
    return MainBottomNav(nav, ::setActive)
}
