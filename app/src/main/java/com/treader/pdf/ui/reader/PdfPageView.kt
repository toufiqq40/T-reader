package com.treader.pdf.ui.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.WordToken
import kotlin.math.abs
import kotlin.math.hypot

class PdfPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private var aspectRatio: Float = 1.294f
    private var readingMode: ReadingMode = ReadingMode.NORMAL
    private var annotations: List<AnnotationEntity> = emptyList()
    private var searchRects: List<Pair<RectF, Boolean>> = emptyList()
    private var pendingNotePoint: Pair<Float, Float>? = null
    private var highlightAlpha: Int = 153

    // Natural 2-handle word selection state
    private var pageWords: List<WordToken> = emptyList()
    private var selStartIdx: Int = -1
    private var selEndIdx: Int = -1
    private var draggingHandle: Int = 0 // 0=none, 1=start, 2=end

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val searchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(100, 47, 128, 237)
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F80ED")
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
    var commentPlacementMode: Boolean = false
    var activeHighlightColorHex: String = "#FFEA00"

    var onHighlightCreated: ((RectF) -> Unit)? = null
    var onLongPressSelect: ((nx: Float, ny: Float) -> Unit)? = null
    var onSelectionUpdated: ((text: String, lineRects: List<RectF>, startPt: Pair<Float, Float>) -> Unit)? = null
    var onSelectionCleared: (() -> Unit)? = null
    var onCommentPlaced: ((nx: Float, ny: Float) -> Unit)? = null
    var onAnnotationTapped: ((AnnotationEntity) -> Unit)? = null

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragRect: RectF? = null
    private var downTouchX = 0f
    private var downTouchY = 0f

    private val longPressDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                if (highlightMode || commentPlacementMode || width <= 0 || height <= 0) return
                onLongPressSelect?.invoke(
                    (e.x / width).coerceIn(0f, 1f),
                    (e.y / height).coerceIn(0f, 1f)
                )
            }
        }
    )

    fun setPageData(
        bmp: Bitmap?,
        estimatedAspect: Float,
        mode: ReadingMode,
        opacityPct: Int,
        pageAnnotations: List<AnnotationEntity>,
        matches: List<Pair<RectF, Boolean>>,
        words: List<WordToken>,
        selectedRange: Pair<Int, Int>?,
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
        pageWords = words
        if (selectedRange != null && words.isNotEmpty()) {
            selStartIdx = selectedRange.first.coerceIn(0, words.lastIndex)
            selEndIdx = selectedRange.second.coerceIn(selStartIdx, words.lastIndex)
        } else {
            selStartIdx = -1
            selEndIdx = -1
        }
        pendingNotePoint = pendingNote

        if (aspectChanged) requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * aspectRatio).toInt().coerceAtLeast(120)
        setMeasuredDimension(w, h)
    }

    private fun computeSelectedLineRects(): List<RectF> {
        if (selStartIdx < 0 || selEndIdx < selStartIdx || pageWords.isEmpty()) return emptyList()
        val lines = mutableListOf<RectF>()
        var cur: RectF? = null
        for (i in selStartIdx..selEndIdx.coerceAtMost(pageWords.lastIndex)) {
            val wr = pageWords[i].rect
            val existing = cur
            if (existing == null || abs(wr.top - existing.top) > 0.018f) {
                cur = RectF(wr)
                lines.add(cur!!)
            } else {
                existing.union(wr)
            }
        }
        return lines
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

        // Highlights & sticky notes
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

        // Natural 2-handle text selection overlay
        if (selStartIdx >= 0 && selEndIdx >= selStartIdx && pageWords.isNotEmpty()) {
            val lineRects = computeSelectedLineRects()
            for (lr in lineRects) {
                val r = RectF(lr.left * width, lr.top * height, lr.right * width, lr.bottom * height)
                canvas.drawRoundRect(r, 4f, 4f, selectPaint)
            }
            val startWord = pageWords[selStartIdx].rect
            val endWord = pageWords[selEndIdx.coerceAtMost(pageWords.lastIndex)].rect
            drawTeardropHandle(canvas, startWord.left * width, startWord.bottom * height, isLeft = true)
            drawTeardropHandle(canvas, endWord.right * width, endWord.bottom * height, isLeft = false)
        }

        // Pending comment icon
        pendingNotePoint?.let { (nx, ny) ->
            drawNoteBubble(canvas, nx * width, ny * height, selected = true)
        }

        // Highlight drag preview
        dragRect?.let { r ->
            val baseColor = try { Color.parseColor(activeHighlightColorHex) } catch (_: Exception) { Color.YELLOW }
            previewPaint.color = Color.argb(highlightAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            canvas.drawRoundRect(r, 5f, 5f, previewPaint)
        }
    }

    private fun drawTeardropHandle(canvas: Canvas, tipX: Float, tipY: Float, isLeft: Boolean) {
        val r = 18f
        val cx = if (isLeft) tipX - r * 0.7f else tipX + r * 0.7f
        val cy = tipY + r * 1.15f
        canvas.drawCircle(cx, cy, r, handlePaint)
        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(cx - (if (isLeft) 0f else r * 0.6f), cy - r * 0.5f)
            lineTo(cx + (if (isLeft) r * 0.6f else 0f), cy - r * 0.5f)
            close()
        }
        canvas.drawPath(path, handlePaint)
    }

    private fun drawNoteBubble(canvas: Canvas, cx: Float, cy: Float, selected: Boolean, scale: Float = 1f) {
        val r = 22f * scale
        canvas.drawCircle(cx, cy, r, noteFillPaint)
        val half = 8f * scale
        canvas.drawLine(cx - half, cy - 4f * scale, cx + half, cy - 4f * scale, noteLinePaint)
        canvas.drawLine(cx - half, cy + 4f * scale, cx + 4f * scale, cy + 4f * scale, noteLinePaint)
        if (selected) canvas.drawCircle(cx, cy, r + 7f * scale, pendingRingPaint)
    }

    private fun findNearestWordIndex(nx: Float, ny: Float): Int {
        if (pageWords.isEmpty()) return -1
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in pageWords.indices) {
            val r = pageWords[i].rect
            val dx = (r.centerX() - nx)
            val dy = (r.centerY() - ny) * 1.4f
            val d = dx * dx + dy * dy
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 1. Dragging either selection teardrop handle
        if (selStartIdx >= 0 && selEndIdx >= selStartIdx && pageWords.isNotEmpty()) {
            val startWord = pageWords[selStartIdx].rect
            val endWord = pageWords[selEndIdx.coerceAtMost(pageWords.lastIndex)].rect
            val sx = startWord.left * width - 12f
            val sy = startWord.bottom * height + 20f
            val ex = endWord.right * width + 12f
            val ey = endWord.bottom * height + 20f

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val dStart = hypot(event.x - sx, event.y - sy)
                    val dEnd = hypot(event.x - ex, event.y - ey)
                    when {
                        dStart <= 68f && dStart <= dEnd -> {
                            draggingHandle = 1
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                        dEnd <= 68f -> {
                            draggingHandle = 2
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> if (draggingHandle != 0) {
                    val nx = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val ny = ((event.y - 24f) / height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val nearest = findNearestWordIndex(nx, ny)
                    if (nearest >= 0) {
                        if (draggingHandle == 1) {
                            selStartIdx = nearest.coerceAtMost(selEndIdx)
                        } else {
                            selEndIdx = nearest.coerceAtLeast(selStartIdx)
                        }
                        invalidate()
                        emitSelection()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (draggingHandle != 0) {
                    draggingHandle = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                    emitSelection()
                    return true
                }
            }
        }

        // 2. Highlight box-drag mode
        if (highlightMode) {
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
                        minOf(dragStartX, curX), minOf(dragStartY, curY),
                        maxOf(dragStartX, curX), maxOf(dragStartY, curY)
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
                        onHighlightCreated?.invoke(
                            RectF(
                                (finalRect.left / width).coerceIn(0f, 1f),
                                (finalRect.top / height).coerceIn(0f, 1f),
                                (finalRect.right / width).coerceIn(0f, 1f),
                                (finalRect.bottom / height).coerceIn(0f, 1f)
                            )
                        )
                    }
                    return true
                }
            }
        }

        // 3. Comment placement mode (returns true on ACTION_DOWN so ACTION_UP delivers!)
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

        // 4. Long-press anywhere on text to start 2-handle selection
        longPressDetector.onTouchEvent(event)

        // 5. Tap existing annotations OR tap away to clear active selection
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
                downTouchX = event.x
                downTouchY = event.y
                if (hitTest(event.x, event.y) != null || selStartIdx >= 0) return true
                return true // Needed so GestureDetector always receives long-press cleanly!
            }
            MotionEvent.ACTION_UP -> {
                if (abs(event.x - downTouchX) < 32f && abs(event.y - downTouchY) < 32f) {
                    val hit = hitTest(event.x, event.y)
                    if (hit != null) {
                        onAnnotationTapped?.invoke(hit)
                        return true
                    }
                    if (selStartIdx >= 0) {
                        onSelectionCleared?.invoke()
                        return true
                    }
                }
            }
        }

        return super.onTouchEvent(event)
    }

    private fun emitSelection() {
        if (selStartIdx < 0 || selEndIdx < selStartIdx || pageWords.isEmpty()) return
        val lines = computeSelectedLineRects()
        val text = (selStartIdx..selEndIdx.coerceAtMost(pageWords.lastIndex))
            .joinToString(" ") { pageWords[it].text }
        val r = pageWords[selEndIdx.coerceAtMost(pageWords.lastIndex)].rect
        onSelectionUpdated?.invoke(text, lines, r.right.coerceIn(0.1f, 0.9f) to r.top.coerceIn(0.1f, 0.9f))
    }
}
