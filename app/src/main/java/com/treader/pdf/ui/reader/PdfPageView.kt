package com.treader.pdf.ui.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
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

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var bitmap: Bitmap? = null
    private var aspectRatio: Float = 1.294f
    private var readingMode: ReadingMode = ReadingMode.NORMAL
    private var annotations: List<AnnotationEntity> = emptyList()
    private var activeAnnotationId: Long = -1L
    private var searchRects: List<Pair<RectF, Boolean>> = emptyList()
    private var pendingNotePoint: Pair<Float, Float>? = null
    private var highlightAlpha: Int = 215

    // Natural 2-handle word selection state
    private var pageWords: List<WordToken> = emptyList()
    private var selStartIdx: Int = -1
    private var selEndIdx: Int = -1
    private var draggingHandle: Int = 0 // 0=none, 1=start, 2=end
    private var draggingNoteAnn: AnnotationEntity? = null
    private var draggingPendingNote: Boolean = false
    private var dragNoteX: Float = 0f
    private var dragNoteY: Float = 0f

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val multiplyXfer = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val activeHighlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2D8CFF")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
    }
    private val searchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 45, 140, 255)
        style = Paint.Style.FILL
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2D8CFF")
        style = Paint.Style.FILL
    }
    private val handleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
    }
    private val noteFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.FILL
    }
    private val noteBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E0B800")
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val noteLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2B2B2B")
        strokeWidth = dp(1.8f)
        strokeCap = Paint.Cap.ROUND
    }
    private val selectedRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2D8CFF")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }
    private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    var highlightMode: Boolean = false
    var commentPlacementMode: Boolean = false
    var activeHighlightColorHex: String = "#FFEA00"

    var onHighlightCreated: ((RectF) -> Unit)? = null
    var onLongPressSelect: ((nx: Float, ny: Float) -> Unit)? = null
    var onSelectionUpdated: ((text: String, lineRects: List<RectF>, startPt: Pair<Float, Float>) -> Unit)? = null
    var onSelectionCleared: (() -> Unit)? = null
    var onSelectionRangeChanged: ((start: Int, end: Int) -> Unit)? = null
    var onCommentPlaced: ((nx: Float, ny: Float) -> Unit)? = null
    var onCommentMoved: ((AnnotationEntity, nx: Float, ny: Float) -> Unit)? = null
    var onPendingNoteMoved: ((nx: Float, ny: Float) -> Unit)? = null
    var onAnnotationTapped: ((AnnotationEntity) -> Unit)? = null
    var onSingleTapCanvas: (() -> Unit)? = null

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragRect: RectF? = null
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var noteDownX = 0f
    private var noteDownY = 0f
    private var noteMoved = false
    private var noteDragFromCommentMode = false

    private fun findNoteBubbleAt(x: Float, y: Float): AnnotationEntity? {
        val hitR = dp(28f)
        return annotations.firstOrNull { ann ->
            ann.isStickyNote && hypot(ann.left * width - x, ann.top * height - y) <= hitR
        }
    }

    private val longPressDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (highlightMode || commentPlacementMode || selStartIdx >= 0) return false
                val hitNote = findNoteBubbleAt(e.x, e.y)
                if (hitNote != null) return false
                val nx = e.x / width.coerceAtLeast(1)
                val ny = e.y / height.coerceAtLeast(1)
                val hitHighlight = annotations.firstOrNull { ann ->
                    !ann.isStickyNote && nx in (ann.left - 0.01f)..(ann.right + 0.01f) &&
                        ny in (ann.top - 0.01f)..(ann.bottom + 0.01f)
                }
                if (hitHighlight != null) return false
                onSingleTapCanvas?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (highlightMode || width <= 0 || height <= 0) return
                // Hold & drag existing sticky note bubble
                val hitNote = findNoteBubbleAt(e.x, e.y)
                if (hitNote != null) {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    draggingNoteAnn = hitNote
                    noteDownX = e.x
                    noteDownY = e.y
                    noteMoved = false
                    noteDragFromCommentMode = false
                    dragNoteX = hitNote.left
                    dragNoteY = hitNote.top
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return
                }
                if (commentPlacementMode) return
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongPressSelect?.invoke(
                    (e.x / width).coerceIn(0f, 1f),
                    (e.y / height).coerceIn(0f, 1f)
                )
            }
        }
    )

    /** Swaps in a freshly rendered bitmap without touching selection or annotation state. */
    fun setBitmap(bmp: Bitmap) {
        val next = bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
        val changed = abs(next - aspectRatio) > 0.02f
        aspectRatio = next
        bitmap = bmp
        if (changed) requestLayout()
        invalidate()
    }

    fun setPageData(
        bmp: Bitmap?,
        estimatedAspect: Float,
        mode: ReadingMode,
        opacityPct: Int,
        pageAnnotations: List<AnnotationEntity>,
        selectedAnnotationId: Long,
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
        // Use fuller alpha on light paper with MULTIPLY so yellow is rich & vibrant
        highlightAlpha = if (mode == ReadingMode.INVERTED_DARK) {
            ((opacityPct.coerceIn(25, 95) / 100f) * 145f).toInt()
        } else {
            ((opacityPct.coerceIn(25, 95) / 100f) * 255f).toInt().coerceIn(85, 255)
        }
        bitmapPaint.colorFilter = mode.createColorFilter()
        annotations = pageAnnotations
        activeAnnotationId = selectedAnnotationId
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
            if (existing == null || abs(wr.centerY() - existing.centerY()) > 0.016f) {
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
        val useMultiply = readingMode != ReadingMode.INVERTED_DARK

        // Isolate PDF bitmap + MULTIPLY highlights inside a layer so black text stays razor sharp!
        val layerId = if (useMultiply && bmp != null && !bmp.isRecycled) {
            canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        } else -1

        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), bitmapPaint)
        } else {
            canvas.drawColor(
                if (readingMode == ReadingMode.INVERTED_DARK) Color.parseColor("#181A1F")
                else Color.WHITE
            )
        }

        // Highlights with Acrobat-style MULTIPLY blending (keeps text pitch black underneath)
        highlightPaint.xfermode = if (useMultiply) multiplyXfer else null
        for (ann in annotations) {
            if (ann.isStickyNote) continue
            val baseColor = try { Color.parseColor(ann.colorHex) } catch (_: Exception) { Color.YELLOW }
            highlightPaint.color = if (useMultiply) {
                // Blend toward white slightly based on opacity slider so MULTIPLY yields crisp vibrant highlight
                val t = (highlightAlpha / 255f).coerceIn(0.3f, 1f)
                val r = (255 - ((255 - Color.red(baseColor)) * t)).toInt()
                val g = (255 - ((255 - Color.green(baseColor)) * t)).toInt()
                val b = (255 - ((255 - Color.blue(baseColor)) * t)).toInt()
                Color.rgb(r, g, b)
            } else {
                Color.argb(highlightAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            }
            val r = RectF(ann.left * width, ann.top * height, ann.right * width, ann.bottom * height)
            canvas.drawRoundRect(r, dp(2.5f), dp(2.5f), highlightPaint)
        }
        highlightPaint.xfermode = null

        // Highlight drag preview inside the same multiply layer
        dragRect?.let { r ->
            val baseColor = try { Color.parseColor(activeHighlightColorHex) } catch (_: Exception) { Color.YELLOW }
            previewPaint.xfermode = if (useMultiply) multiplyXfer else null
            previewPaint.color = if (useMultiply) {
                Color.rgb(Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            } else {
                Color.argb(highlightAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            }
            canvas.drawRoundRect(r, dp(2.5f), dp(2.5f), previewPaint)
            previewPaint.xfermode = null
        }

        if (layerId >= 0) {
            canvas.restoreToCount(layerId)
        }

        // Crisp blue selection outline around the active highlight
        for (ann in annotations) {
            if (!ann.isStickyNote && ann.id == activeAnnotationId) {
                val r = RectF(ann.left * width, ann.top * height, ann.right * width, ann.bottom * height)
                canvas.drawRoundRect(r, dp(2.5f), dp(2.5f), activeHighlightStrokePaint)
            }
        }

        // Search match boxes
        for ((normRect, isCurrent) in searchRects) {
            searchPaint.color = if (isCurrent) Color.argb(170, 250, 15, 0)
            else Color.argb(120, 255, 159, 28)
            val r = RectF(normRect.left * width, normRect.top * height, normRect.right * width, normRect.bottom * height)
            canvas.drawRoundRect(r, dp(2f), dp(2f), searchPaint)
        }

        // Sticky note speech bubbles drawn on top (clean crisp yellow + dashed blue ring when selected)
        for (ann in annotations) {
            if (ann.isStickyNote) {
                val isDragged = draggingNoteAnn?.id == ann.id
                val bx = if (isDragged) dragNoteX * width else ann.left * width
                val by = if (isDragged) dragNoteY * height else ann.top * height
                drawNoteBubble(canvas, bx, by, selected = isDragged || ann.id == activeAnnotationId)
            } else if (ann.note.isNotBlank()) {
                val rRight = ann.right * width
                val rTop = ann.top * height
                drawNoteBubble(canvas, rRight, rTop, selected = ann.id == activeAnnotationId, scale = 0.72f)
            }
        }

        // Natural 2-handle text selection overlay
        if (selStartIdx >= 0 && selEndIdx >= selStartIdx && pageWords.isNotEmpty()) {
            val lineRects = computeSelectedLineRects()
            for (lr in lineRects) {
                val r = RectF(lr.left * width, lr.top * height, lr.right * width, lr.bottom * height)
                canvas.drawRoundRect(r, dp(2f), dp(2f), selectPaint)
            }
            val startWord = pageWords[selStartIdx].rect
            val endWord = pageWords[selEndIdx.coerceAtMost(pageWords.lastIndex)].rect
            drawTeardropHandle(canvas, startWord.left * width, startWord.bottom * height, isLeft = true)
            drawTeardropHandle(canvas, endWord.right * width, endWord.bottom * height, isLeft = false)
        }

        // Pending comment icon (draggable anywhere before saving!)
        pendingNotePoint?.let { (nx, ny) ->
            val bx = if (draggingPendingNote) dragNoteX * width else nx * width
            val by = if (draggingPendingNote) dragNoteY * height else ny * height
            drawNoteBubble(canvas, bx, by, selected = true)
        }
    }

    private fun handleCenter(tipX: Float, tipY: Float, isLeft: Boolean): Pair<Float, Float> {
        val r = dp(11f)
        val cx = if (isLeft) tipX - r * 0.75f else tipX + r * 0.75f
        val cy = tipY + r * 1.15f
        return cx to cy
    }

    private fun drawTeardropHandle(canvas: Canvas, tipX: Float, tipY: Float, isLeft: Boolean) {
        val r = dp(11f)
        val (cx, cy) = handleCenter(tipX, tipY, isLeft)
        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(cx - (if (isLeft) 0f else r * 0.65f), cy - r * 0.45f)
            lineTo(cx + (if (isLeft) r * 0.65f else 0f), cy - r * 0.45f)
            close()
        }
        canvas.drawCircle(cx, cy, r, handleFillPaint)
        canvas.drawPath(path, handleFillPaint)
        canvas.drawCircle(cx, cy, r, handleBorderPaint)
    }

    private fun drawNoteBubble(canvas: Canvas, cx: Float, cy: Float, selected: Boolean, scale: Float = 1f) {
        val r = dp(13.5f) * scale
        canvas.drawCircle(cx, cy, r, noteFillPaint)
        canvas.drawCircle(cx, cy, r, noteBorderPaint)
        val half = dp(5f) * scale
        canvas.drawLine(cx - half, cy - dp(2.4f) * scale, cx + half, cy - dp(2.4f) * scale, noteLinePaint)
        canvas.drawLine(cx - half, cy + dp(2.4f) * scale, cx + dp(2.5f) * scale, cy + dp(2.4f) * scale, noteLinePaint)
        if (selected) canvas.drawCircle(cx, cy, r + dp(4.5f) * scale, selectedRingPaint)
    }

    private fun findNearestWordIndex(nx: Float, ny: Float): Int {
        if (pageWords.isEmpty()) return -1
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in pageWords.indices) {
            val r = pageWords[i].rect
            val dx = (r.centerX() - nx)
            val dy = (r.centerY() - ny) * 1.6f
            val d = dx * dx + dy * dy
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Multi-touch: let ZoomLayout take over cleanly WITHOUT clearing active text selection!
        if (event.pointerCount > 1) {
            if (draggingHandle != 0 || draggingNoteAnn != null) {
                draggingHandle = 0
                draggingNoteAnn = null
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
            }
            return false
        }

        // 0a. Active drag of an existing sticky note comment bubble
        draggingNoteAnn?.let { noteAnn ->
            val nx = (event.x / width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
            val ny = (event.y / height.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(event.x - noteDownX, event.y - noteDownY) > dp(8f)) noteMoved = true
                    if (noteMoved) {
                        dragNoteX = nx
                        dragNoteY = ny
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    draggingNoteAnn = null
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (noteMoved) onCommentMoved?.invoke(noteAnn, nx, ny)
                        else if (noteDragFromCommentMode) onAnnotationTapped?.invoke(noteAnn)
                    }
                    invalidate()
                    return true
                }
                else -> Unit
            }
        }

        // 0b. Hold & drag the pending new comment bubble before saving
        pendingNotePoint?.let { (pnx, pny) ->
            val hitR = dp(34f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (hypot(event.x - pnx * width, event.y - pny * height) <= hitR) {
                        draggingPendingNote = true
                        dragNoteX = pnx
                        dragNoteY = pny
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
                MotionEvent.ACTION_MOVE -> if (draggingPendingNote) {
                    dragNoteX = (event.x / width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                    dragNoteY = (event.y / height.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (draggingPendingNote) {
                    draggingPendingNote = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    val nx = (event.x / width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                    val ny = (event.y / height.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                    pendingNotePoint = nx to ny
                    onPendingNoteMoved?.invoke(nx, ny)
                    invalidate()
                    return true
                }
            }
        }

        // 1. Dragging either selection teardrop handle (generous 44dp hit target!)
        if (selStartIdx >= 0 && selEndIdx >= selStartIdx && pageWords.isNotEmpty()) {
            val startWord = pageWords[selStartIdx].rect
            val endWord = pageWords[selEndIdx.coerceAtMost(pageWords.lastIndex)].rect
            val (sx, sy) = handleCenter(startWord.left * width, startWord.bottom * height, isLeft = true)
            val (ex, ey) = handleCenter(endWord.right * width, endWord.bottom * height, isLeft = false)
            val hitRadius = dp(44f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val dStart = minOf(
                        hypot(event.x - sx, event.y - sy),
                        hypot(event.x - startWord.left * width, event.y - startWord.bottom * height)
                    )
                    val dEnd = minOf(
                        hypot(event.x - ex, event.y - ey),
                        hypot(event.x - endWord.right * width, event.y - endWord.bottom * height)
                    )
                    when {
                        dStart <= hitRadius && dStart <= dEnd -> {
                            draggingHandle = 1
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                        dEnd <= hitRadius -> {
                            draggingHandle = 2
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> if (draggingHandle != 0) {
                    val nx = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val ny = ((event.y - dp(22f)) / height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val nearest = findNearestWordIndex(nx, ny)
                    if (nearest >= 0) {
                        if (draggingHandle == 1) {
                            selStartIdx = nearest.coerceAtMost(selEndIdx)
                        } else {
                            selEndIdx = nearest.coerceAtLeast(selStartIdx)
                        }
                        invalidate()
                        onSelectionRangeChanged?.invoke(selStartIdx, selEndIdx)
                        emitSelection()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> if (draggingHandle != 0) {
                    draggingHandle = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                    emitSelection()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> if (draggingHandle != 0) {
                    draggingHandle = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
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
                    if (finalRect != null && finalRect.width() > dp(10f) && finalRect.height() > dp(8f) && width > 0 && height > 0) {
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

        // 3. Comment placement mode
        if (commentPlacementMode) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downTouchX = event.x
                    downTouchY = event.y
                    val hitNote = findNoteBubbleAt(event.x, event.y)
                    if (hitNote != null) {
                        draggingNoteAnn = hitNote
                        dragNoteX = hitNote.left
                        dragNoteY = hitNote.top
                        noteDownX = event.x
                        noteDownY = event.y
                        noteMoved = false
                        noteDragFromCommentMode = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.x - downTouchX) < dp(16f) && abs(event.y - downTouchY) < dp(16f)) {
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

        // 5. Tap existing annotations OR intentional tap away to clear active selection
        val hitTest: (Float, Float) -> AnnotationEntity? = { x, y ->
            val nx = x / width.coerceAtLeast(1)
            val ny = y / height.coerceAtLeast(1)
            val pad = dp(24f)
            annotations.firstOrNull { ann ->
                if (ann.isStickyNote) {
                    val d = hypot((ann.left - nx) * width, (ann.top - ny) * height)
                    d <= pad
                } else {
                    nx in (ann.left - 0.01f)..(ann.right + 0.01f) && ny in (ann.top - 0.01f)..(ann.bottom + 0.01f)
                }
            }
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downTouchX = event.x
                downTouchY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (abs(event.x - downTouchX) < dp(12f) && abs(event.y - downTouchY) < dp(12f)) {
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
