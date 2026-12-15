package com.hakunaa.app.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Crop adjust for Govt Form Resize: the frame always keeps the
 * exact target ratio (width:height from the requirement), drag
 * moves it, pinch / corner-drag zooms it. What is inside the
 * frame is exactly what the output contains — face / signature
 * never cut by surprise. Normalized crop rect out.
 */
class GovtCropView(context: Context) : View(context) {

    var bitmap: Bitmap? = null
        set(value) { field = value; resetCrop(); invalidate() }
    var targetAspect: Float = 2f / 3f
        set(value) { if (value > 0f && value != field) { field = value; resetCrop(); invalidate() } }
    var onCropChanged: (() -> Unit)? = null

    /** Normalized (0..1 of bitmap) crop rect. */
    var crop = RectF(0f, 0f, 1f, 1f)
        private set

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastX = 0f
    private var lastY = 0f
    private var draggingCorner = false

    private val scaler = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomBy(1f / d.scaleFactor)
                return true
            }
        })

    private fun resetCrop() {
        val b = bitmap ?: return
        val srcAspect = b.width.toFloat() / b.height
        crop = if (srcAspect > targetAspect) {
            val w = targetAspect / srcAspect
            RectF((1f - w) / 2f, 0f, (1f + w) / 2f, 1f)
        } else {
            val h = srcAspect / targetAspect
            // Top-biased default keeps faces in frame.
            val top = (1f - h) * 0.35f
            RectF(0f, top, 1f, top + h)
        }
    }

    private fun imageRect(): RectF {
        val b = bitmap ?: return RectF()
        val scale = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * scale
        val h = b.height * scale
        return RectF((width - w) / 2f, (height - h) / 2f,
            (width + w) / 2f, (height + h) / 2f)
    }

    private fun frameRect(): RectF {
        val img = imageRect()
        return RectF(
            img.left + crop.left * img.width(),
            img.top + crop.top * img.height(),
            img.left + crop.right * img.width(),
            img.top + crop.bottom * img.height()
        )
    }

    private fun zoomBy(factor: Float) {
        val b = bitmap ?: return
        val srcAspect = b.width.toFloat() / b.height
        val maxW = if (srcAspect > targetAspect) targetAspect / srcAspect else 1f
        val maxH = if (srcAspect > targetAspect) 1f else srcAspect / targetAspect
        val newW = (crop.width() * factor).coerceIn(maxW * 0.15f, maxW)
        val newH = newW * (maxH / maxW)
        val cx = crop.centerX()
        val cy = crop.centerY()
        crop.left = (cx - newW / 2f).coerceIn(0f, 1f - newW)
        crop.top = (cy - newH / 2f).coerceIn(0f, 1f - newH)
        crop.right = crop.left + newW
        crop.bottom = crop.top + newH
        invalidate(); onCropChanged?.invoke()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(event)
        val img = imageRect()
        val frame = frameRect()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x; lastY = event.y
                val cornerDist = max(
                    kotlin.math.abs(event.x - frame.right),
                    kotlin.math.abs(event.y - frame.bottom)
                )
                draggingCorner = cornerDist < 56f * resources.displayMetrics.density / 2f
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1) {
                    if (draggingCorner) {
                        val dx = (event.x - lastX) / img.width()
                        if (crop.width() > 0f) zoomBy(1f + dx / crop.width())
                    } else {
                        val dx = (event.x - lastX) / img.width()
                        val dy = (event.y - lastY) / img.height()
                        val w = crop.width(); val h = crop.height()
                        crop.left = (crop.left + dx).coerceIn(0f, 1f - w)
                        crop.top = (crop.top + dy).coerceIn(0f, 1f - h)
                        crop.right = crop.left + w; crop.bottom = crop.top + h
                        invalidate(); onCropChanged?.invoke()
                    }
                }
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingCorner = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = bitmap ?: run {
            paint.color = Color.parseColor("#90A4AE")
            paint.textSize = 15f * resources.displayMetrics.density
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText("Pick an image to adjust crop",
                width / 2f, height / 2f, paint)
            return
        }
        val img = imageRect()
        canvas.drawBitmap(b, null, img, Paint(Paint.FILTER_BITMAP_FLAG))
        val f = frameRect()
        // Dim outside frame.
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(150, 0, 0, 0)
        canvas.drawRect(img.left, img.top, img.right, f.top, paint)
        canvas.drawRect(img.left, f.bottom, img.right, img.bottom, paint)
        canvas.drawRect(img.left, f.top, f.left, f.bottom, paint)
        canvas.drawRect(f.right, f.top, img.right, f.bottom, paint)
        // Rule-of-thirds grid.
        paint.style = Paint.Style.STROKE
        paint.color = Color.argb(120, 255, 255, 255)
        paint.strokeWidth = 1f
        for (i in 1..2) {
            val x = f.left + f.width() * i / 3f
            val y = f.top + f.height() * i / 3f
            canvas.drawLine(x, f.top, x, f.bottom, paint)
            canvas.drawLine(f.left, y, f.right, y, paint)
        }
        // Frame + corner handles.
        paint.color = Color.parseColor("#00BFA5")
        paint.strokeWidth = 3f * resources.displayMetrics.density / 2f
        canvas.drawRect(f, paint)
        paint.style = Paint.Style.FILL
        val r = 7f * resources.displayMetrics.density / 2f
        listOf(f.left to f.top, f.right to f.top,
            f.left to f.bottom, f.right to f.bottom).forEach { (x, y) ->
            canvas.drawCircle(x, y, r, paint)
        }
    }
}
