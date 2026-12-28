package com.treader.pdf.ui.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.pdf.ReadingMode
import kotlin.math.abs

class PdfPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private var aspectRatio: Float = 1.294f
    private var readingMode: ReadingMode = ReadingMode.NORMAL
    private var annotations: List<AnnotationEntity> = emptyList()
    private var searchRects: List<Pair<RectF, Boolean>> = emptyList()
    private var selectionRects: List<RectF> = emptyList()
    private var pendingNotePoint: Pair<Float, Float>? = null
    private var highlightAlpha: Int = 153 // 60% vivid default

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val searchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(105, 47, 128, 237)
        style = Paint.Style.FILL
    }
    private val noteFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.FILL
    }
    private val noteLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2B2B2B")
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }
    private val pendingRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F80ED")
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }
    private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    var highlightMode: Boolean = false
    var selectMode: Boolean = false
    var commentPlacementMode: Boolean = false
    var activeHighlightColorHex: String = "#FFEA00"

    var onHighlightCreated: ((RectF) -> Unit)? = null
    var onSelectionDragged: ((RectF) -> Unit)? = null
    var onCommentPlaced: ((nx: Float, ny: Float) -> Unit)? = null
    var onAnnotationTapped: ((AnnotationEntity) -> Unit)? = null

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragRect: RectF? = null
    private var downTouchX = 0f
    private var downTouchY = 0f

    fun setPageData(
        bmp: Bitmap?,
        estimatedAspect: Float,
        mode: ReadingMode,
        opacityPct: Int,
        pageAnnotations: List<AnnotationEntity>,
        matches: List<Pair<RectF, Boolean>>,
        selectedBoxes: List<RectF>,
        pendingNote: Pair<Float, Float>? = null
    ) {
        val nextAspect = if (bmp != null && bmp.width > 0) {
            bmp.height.toFloat() / bmp.width.toFloat()
        } else estimatedAspect

        val aspectChanged = abs(nextAspect - aspectRatio) > 0.02f
        aspectRatio = nextAspect
        bitmap = bmp
        readingMode = mode
        highlightAlpha = ((opacityPct.coerceIn(25, 95) / 100f) * 255f).toInt()
        bitmapPaint.colorFilter = mode.createColorFilter()
        annotations = pageAnnotations
        searchRects = matches
        selectionRects = selectedBoxes
        pendingNotePoint = pendingNote

        if (aspectChanged) requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * aspectRatio).toInt().coerceAtLeast(120)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), bitmapPaint)
        } else {
            canvas.drawColor(
                if (readingMode == ReadingMode.INVERTED_DARK) Color.parseColor("#181A1F")
                else Color.WHITE
            )
        }

        // Search match boxes
        for ((normRect, isCurrent) in searchRects) {
            searchPaint.color = if (isCurrent) Color.argb(165, 250, 15, 0)
            else Color.argb(120, 255, 159, 28)
            val r = RectF(normRect.left * width, normRect.top * height, normRect.right * width, normRect.bottom * height)
            canvas.drawRoundRect(r, 4f, 4f, searchPaint)
        }

        // Vivid highlights & sticky notes
        for (ann in annotations) {
            if (ann.isStickyNote) {
                drawNoteBubble(canvas, ann.left * width, ann.top * height, selected = false)
            } else {
                val baseColor = try { Color.parseColor(ann.colorHex) } catch (_: Exception) { Color.YELLOW }
                highlightPaint.color = Color.argb(
                    highlightAlpha,
                    Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor)
                )
                val r = RectF(ann.left * width, ann.top * height, ann.right * width, ann.bottom * height)
                canvas.drawRoundRect(r, 5f, 5f, highlightPaint)
                if (ann.note.isNotBlank()) {
                    drawNoteBubble(canvas, r.right, r.top, selected = false, scale = 0.72f)
                }
            }
        }

        // Selected text boxes
        for (sr in selectionRects) {
            val r = RectF(sr.left * width, sr.top * height, sr.right * width, sr.bottom * height)
            canvas.drawRoundRect(r, 4f, 4f, selectPaint)
        }

        // Pending comment icon (dashed blue selection ring)
        pendingNotePoint?.let { (nx, ny) ->
            drawNoteBubble(canvas, nx * width, ny * height, selected = true)
        }

        // Active drag preview
        dragRect?.let { r ->
            if (selectMode) {
                canvas.drawRoundRect(r, 4f, 4f, selectPaint)
            } else {
                val baseColor = try { Color.parseColor(activeHighlightColorHex) } catch (_: Exception) { Color.YELLOW }
                previewPaint.color = Color.argb(highlightAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                canvas.drawRoundRect(r, 5f, 5f, previewPaint)
            }
        }
    }

    private fun drawNoteBubble(canvas: Canvas, cx: Float, cy: Float, selected: Boolean, scale: Float = 1f) {
        val r = 22f * scale
        canvas.drawCircle(cx, cy, r, noteFillPaint)
        val half = 8f * scale
        canvas.drawLine(cx - half, cy - 4f * scale, cx + half, cy - 4f * scale, noteLinePaint)
        canvas.drawLine(cx - half, cy + 4f * scale, cx + 4f * scale, cy + 4f * scale, noteLinePaint)
        if (selected) {
            canvas.drawCircle(cx, cy, r + 7f * scale, pendingRingPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 1. Drag modes (Highlight OR Text Select)
        if (highlightMode || selectMode) {
            parent?.requestDisallowInterceptTouchEvent(true)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.x.coerceIn(0f, width.toFloat())
                    dragStartY = event.y.coerceIn(0f, height.toFloat())
                    dragRect = RectF(dragStartX, dragStartY, dragStartX, dragStartY)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val curX = event.x.coerceIn(0f, width.toFloat())
                    val curY = event.y.coerceIn(0f, height.toFloat())
                    dragRect = RectF(
                        minOf(dragStartX, curX),
                        minOf(dragStartY, curY),
                        maxOf(dragStartX, curX),
                        maxOf(dragStartY, curY)
                    )
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val finalRect = dragRect
                    dragRect = null
                    invalidate()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (finalRect != null && finalRect.width() > 20f && finalRect.height() > 14f && width > 0 && height > 0) {
                        val norm = RectF(
                            (finalRect.left / width).coerceIn(0f, 1f),
                            (finalRect.top / height).coerceIn(0f, 1f),
                            (finalRect.right / width).coerceIn(0f, 1f),
                            (finalRect.bottom / height).coerceIn(0f, 1f)
                        )
                        if (selectMode) onSelectionDragged?.invoke(norm)
                        else onHighlightCreated?.invoke(norm)
                    }
                    return true
                }
            }
        }

        // 2. Comment placement mode (MUST return true on ACTION_DOWN so ACTION_UP arrives!)
        if (commentPlacementMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downTouchX = event.x
                    downTouchY = event.y
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.x - downTouchX) < 36f && abs(event.y - downTouchY) < 36f) {
                        val nx = (event.x / width.coerceAtLeast(1)).coerceIn(0.06f, 0.94f)
                        val ny = (event.y / height.coerceAtLeast(1)).coerceIn(0.06f, 0.94f)
                        onCommentPlaced?.invoke(nx, ny)
                    }
                    return true
                }
            }
        }

        // 3. Tapping existing sticky notes / highlights in normal reading mode
        val hitTest: (Float, Float) -> AnnotationEntity? = { x, y ->
            val nx = x / width.coerceAtLeast(1)
            val ny = y / height.coerceAtLeast(1)
            annotations.firstOrNull { ann ->
                if (ann.isStickyNote) {
                    val dx = (ann.left - nx) * width
                    val dy = (ann.top - ny) * height
                    (dx * dx + dy * dy) <= 44f * 44f
                } else {
                    nx in ann.left..ann.right && ny in ann.top..ann.bottom
                }
            }
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (hitTest(event.x, event.y) != null) {
                    downTouchX = event.x
                    downTouchY = event.y
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (abs(event.x - downTouchX) < 32f && abs(event.y - downTouchY) < 32f) {
                    val hit = hitTest(event.x, event.y)
                    if (hit != null) {
                        onAnnotationTapped?.invoke(hit)
                        return true
                    }
                }
            }
        }

        return super.onTouchEvent(event)
    }
}
