package com.hakunaa.app.image

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.femilaa.app.R
import com.hakunaa.app.core.FileUtils
import java.io.File

/**
 * The professional save confirmation (v0.1.123 in Convert, v0.1.124
 * in EVERY save place): a clear popup — NOT a small line at the
 * bottom. Shows the saved file (thumbnail + name), where it went,
 * and its size, with Open / Share / Done actions — like
 * professional apps. The thumbnail shows the input photo (the
 * same image) — the saved file itself may not decode in-app
 * (TIFF).
 */
object SavedDialog {

    fun show(
        activity: AppCompatActivity,
        outFile: File,
        savedUri: Uri,
        format: ImageCompressor.Format,
        thumbFile: File? = null,
        onDismiss: (() -> Unit)? = null,
        // v0.1.176: theme accent — teal by default (Image tools);
        // PDF tools pass R.color.femilaa_blue.
        accentRes: Int = R.color.femilaa_teal
    ) {
        // C-4 (2026-12-06): never post a dialog to a finished
        // activity — the callers are worker threads with no
        // cancellation (BadTokenException). Same isAlive check
        // as WhatsAppOptimizeActivity, here on the passed activity.
        if (activity.isDestroyed || activity.isFinishing) return
        val density = activity.resources.displayMetrics.density
        // Contrast (audit): white text on the raw teal #00BFA5 is
        // 2.33:1 (Dark #11B7A0: 2.53:1) and on PDF blue #1E88E5
        // 3.68:1 (Dark #71A4F4: 2.52:1) — below 4.5:1. The filled
        // check circle / Done button use a minimally darkened
        // same-hue accent (white on it: 4.56–4.60:1). Outline
        // Open/Share text uses that darkened accent in Light (on
        // white) and keeps the bright accent in Dark (on the dark
        // surface: 6.78:1 teal / 6.79:1 blue).
        val accent = activity.getColor(accentRes)
        val filledAccent = if (accentRes == R.color.femilaa_blue) {
            com.hakunaa.app.core.AppTheme.pick(
                Color.parseColor("#1B78CB"), Color.parseColor("#5276B0")
            )
        } else {
            com.hakunaa.app.core.AppTheme.pick(
                Color.parseColor("#008573"), Color.parseColor("#0C8474")
            )
        }
        val outlineAccent = com.hakunaa.app.core.AppTheme.pick(filledAccent, accent)
        val dialog = com.hakunaa.app.core.AppTheme.dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setCancelable(true)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
        }
        val card = MaterialCardView(activity).apply {
            radius = 20f * density
            cardElevation = 8f * density
            strokeWidth = (1 * density).toInt().coerceAtLeast(1)
            strokeColor = com.hakunaa.app.core.AppTheme.liteBorder()
            setCardBackgroundColor(activity.getColor(R.color.femilaa_surface))
        }
        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                (24 * density).toInt(), (24 * density).toInt(),
                (24 * density).toInt(), (20 * density).toInt()
            )
        }
        val icon = TextView(activity).apply {
            text = "✓"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(activity.getColor(android.R.color.white))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(filledAccent)
            }
            layoutParams = LinearLayout.LayoutParams(
                (48 * density).toInt(), (48 * density).toInt()
            )
        }
        val title = TextView(activity).apply {
            text = "Saved"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(activity.getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        val thumb = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                (120 * density).toInt(), (120 * density).toInt()
            ).apply { topMargin = (16 * density).toInt() }
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(activity.getColor(R.color.femilaa_outline))
                cornerRadius = 12f * density
            }
            clipToOutline = true
        }
        // v0.1.270 (C2): decode CAPPED at 512px with EXIF rotation
        // (FileUtils.decodeBitmapWithExif) — the old code decoded
        // the full-resolution file on the UI thread, so a 50 MP
        // photo allocated ~200 MB and could OOM the app at the
        // moment of success. The thumb is 120dp on screen, so a
        // 512px decode looks identical. A TIFF input returns null
        // here (BitmapFactory cannot decode TIFF) — the thumb
        // stays blank, as before; no TIFF decoder is added.
        // 2026-12-06 (audit L-3): the decode runs on a background
        // thread now — even capped, a decode on the UI thread
        // janks the success moment. The bitmap is posted back on
        // the UI thread; thumbDropped (set in the dismiss listener,
        // same thread as the post) guarantees a bitmap decoded
        // after the dialog went away is recycled, never set into
        // the dead view and never double-recycled.
        var thumbBmp: Bitmap? = null
        var thumbDropped = false
        thumbFile?.let { file ->
            Thread {
                val bmp = try {
                    FileUtils.decodeBitmapWithExif(file.absolutePath, 512)
                } catch (_: Throwable) {
                    null
                }
                activity.runOnUiThread {
                    if (thumbDropped) {
                        try { bmp?.recycle() } catch (_: Throwable) { }
                    } else if (bmp != null) {
                        thumbBmp = bmp
                        thumb.setImageBitmap(bmp)
                    }
                }
            }.start()
        }
        val name = TextView(activity).apply {
            text = outFile.name
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(activity.getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val details = TextView(activity).apply {
            text = "Pictures/Femilaa • ${FileUtils.formatSize(outFile.length())} • ${format.name}"
            textSize = 13f
            setTextColor(activity.getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (4 * density).toInt(), 0, 0)
        }
        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (20 * density).toInt(), 0, 0)
        }
        fun actionButton(text: String, filled: Boolean): MaterialButton {
            return MaterialButton(activity).apply {
                this.text = text
                cornerRadius = (12 * density).toInt()
                setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (4 * density).toInt()
                    marginEnd = (4 * density).toInt()
                }
                if (filled) {
                    setTextColor(activity.getColor(android.R.color.white))
                    backgroundTintList = ColorStateList.valueOf(filledAccent)
                } else {
                    setTextColor(outlineAccent)
                    backgroundTintList = ColorStateList.valueOf(activity.getColor(R.color.femilaa_surface))
                    strokeColor = ColorStateList.valueOf(outlineAccent)
                    strokeWidth = (1 * density).toInt()
                }
            }
        }
        val openBtn = actionButton("Open", false)
        val shareBtn = actionButton("Share", false)
        val doneBtn = actionButton("Done", true)
        // 2026-12-06 (LOW): one action only — a double-tap on
        // Open / Share used to fire two intents.
        var actionFired = false
        openBtn.setOnClickListener {
            if (actionFired) return@setOnClickListener
            actionFired = true
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(savedUri, format.mime)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(intent)
            } catch (_: Throwable) {
                Toast.makeText(activity, "No app can open this format", Toast.LENGTH_SHORT).show()
            }
            dialog.dismiss()
        }
        shareBtn.setOnClickListener {
            if (actionFired) return@setOnClickListener
            actionFired = true
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = format.mime
                    putExtra(android.content.Intent.EXTRA_STREAM, savedUri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(android.content.Intent.createChooser(intent, "Share"))
            } catch (_: Throwable) {
                Toast.makeText(activity, "Couldn't share", Toast.LENGTH_SHORT).show()
            }
            dialog.dismiss()
        }
        doneBtn.setOnClickListener { dialog.dismiss() }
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
        // v0.1.270 (C2): recycle the thumbnail bitmap when the
        // dialog goes away — it used to leak one bitmap per save.
        dialog.setOnDismissListener {
            thumbDropped = true
            try { thumbBmp?.recycle() } catch (_: Throwable) { }
            thumbBmp = null
            onDismiss?.invoke()
        }
        dialog.show()
    }
}
