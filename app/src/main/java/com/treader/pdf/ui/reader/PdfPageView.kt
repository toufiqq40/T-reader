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
    // Handle drag: the other end stays fixed, so the two ends may cross freely
    private var draggingHandle = false
    private var draggingIsStart = true
    private var fixedIdx = -1
    private var grabDx = 0f
    private var grabDy = 0f
    // While the auto-zoom-on-grab animation runs, the finger's *local* coordinates shift even
    // if the finger is still, so grab offsets are re-anchored from the last touch point and
    // the selection itself is not updated until the zoom lands (see onHandleDragStarted).
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var reanchoringForZoom = false
    private val reanchorRunnable = Runnable {
        if (draggingHandle) reanchorGrab(lastTouchX, lastTouchY)
        reanchoringForZoom = false
    }

    // ---- Cached drawing geometry -------------------------------------------------------------
    // onDraw used to rebuild union Paths (Path.op) and parse colours for every highlight on
    // every frame — including every frame of a pinch/scroll. Paths/colours are now built once
    // per data/size change and reused by onDraw.
    private var pathsDirty = true
    private var cachedHighlightPaths: List<Path> = emptyList()
    private var cachedHighlightPaintColors: List<Int> = emptyList()
    private var cachedActivePaths: List<Path> = emptyList()
    // (x, y, selected) view-space anchors for the small note bubbles on commented highlights
    private var cachedCommentAnchors: List<Triple<Float, Float, Boolean>> = emptyList()
    private var cachedSearchViewRects: List<Pair<RectF, Boolean>> = emptyList()
    private var cachedSelectionLines: List<RectF> = emptyList()
    private var cachedSelectionPath: Path? = null
    private var startWordViewRect: RectF? = null
    private var endWordViewRect: RectF? = null
    private val pageDestRect = RectF()
    private val parsedColorCache = mutableMapOf<String, Int>()
    private var bgColor: Int = Color.WHITE
    private val searchCurrentColor = Color.argb(170, 250, 15, 0)
    private val searchOtherColor = Color.argb(120, 255, 159, 28)
    private var tapHandled = false
    private var multiTouch = false
    private var highlightGroups: List<List<AnnotationEntity>> = emptyList()
    private var draggingNoteAnn: AnnotationEntity? = null
    private var draggingPendingNote: Boolean = false
    private var dragNoteX: Float = 0f
    private var dragNoteY: Float = 0f

    // FILTER_BITMAP keeps scaled pages smooth; DITHER_FLAG is deliberately gone — it speckles
    // gradients/photos and slightly roughens thin diagram strokes and formula rules.
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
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
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1A73E8") }
    private val handleOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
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
    /** Fired when a handle is grabbed; returns true if the host zoomed the page to the handle. */
    var onHandleDragStarted: ((rawX: Float, rawY: Float) -> Boolean)? = null
    var onCommentPlaced: ((nx: Float, ny: Float) -> Unit)? = null
    var onCommentMoved: ((AnnotationEntity, nx: Float, ny: Float) -> Unit)? = null
    var onPendingNoteMoved: ((nx: Float, ny: Float) -> Unit)? = null
    var onAnnotationTapped: ((AnnotationEntity) -> Unit)? = null
    var onSingleTapCanvas: (() -> Unit)? = null
    /** Returns true if the tap followed a link or contents entry. */
    var onLinkTap: ((nx: Float, ny: Float) -> Boolean)? = null
    var zoomScale: () -> Float = { 1f }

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
                if (highlightMode || commentPlacementMode || selStartIdx >= 0 || tapHandled) return false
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
        pendingNote: Pair<Float, Float>? = null,
        highlightGroupsOverride: List<List<AnnotationEntity>>? = null
    ) {
        val nextAspect = if (bmp != null && bmp.width > 0) {
            bmp.height.toFloat() / bmp.width.toFloat()
        } else estimatedAspect

        val aspectChanged = abs(nextAspect - aspectRatio) > 0.02f
        aspectRatio = nextAspect
        bitmap = bmp
        applyReadingAppearance(mode, opacityPct)
        annotations = pageAnnotations
        // The adapter caches groups per page (grouping sorts a copy on every bind otherwise);
        // compute here only when no cached groups were supplied.
        highlightGroups = highlightGroupsOverride
            ?: TextSelection.groupHighlights(pageAnnotations.filter { !it.isStickyNote })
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

        pathsDirty = true
        rebuildSelectionCache()
        if (aspectChanged) requestLayout()
        invalidate()
    }

    /** Lightweight reading-mode/opacity update: repaints this page without re-rendering it. */
    fun setReadingAppearance(mode: ReadingMode, opacityPct: Int) {
        applyReadingAppearance(mode, opacityPct)
        pathsDirty = true
        invalidate()
    }

    fun setActiveAnnotationId(id: Long) {
        if (activeAnnotationId == id) return
        activeAnnotationId = id
        pathsDirty = true
        invalidate()
    }

    fun refreshForModeFlags() {
        invalidate()
    }

    private fun applyReadingAppearance(mode: ReadingMode, opacityPct: Int) {
        readingMode = mode
        // Use fuller alpha on light paper with MULTIPLY so yellow is rich & vibrant
        highlightAlpha = if (mode == ReadingMode.INVERTED_DARK) {
            ((opacityPct.coerceIn(25, 95) / 100f) * 145f).toInt()
        } else {
            ((opacityPct.coerceIn(25, 95) / 100f) * 255f).toInt().coerceIn(85, 255)
        }
        bitmapPaint.colorFilter = mode.createColorFilter()
        bgColor = if (mode == ReadingMode.INVERTED_DARK) COLOR_DARK_BG else Color.WHITE
    }

    private fun parseColorCached(hex: String): Int =
        parsedColorCache.getOrPut(hex) { try { Color.parseColor(hex) } catch (_: Exception) { Color.YELLOW } }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            pathsDirty = true
            pageDestRect.set(0f, 0f, w.toFloat(), h.toFloat())
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * aspectRatio).toInt().coerceAtLeast(120)
        setMeasuredDimension(w, h)
    }

    private fun computeSelectedLineRects(): List<RectF> =
        if (selEndIdx < selStartIdx) emptyList()
        else TextSelection.lineRects(pageWords, selStartIdx, selEndIdx)

    private fun toView(r: RectF) = RectF(r.left * width, r.top * height, r.right * width, r.bottom * height)

    /** A single outline for all lines, so overlapping boxes are painted only once. */
    private fun unionPath(rects: List<RectF>): Path {
        val path = Path()
        if (rects.size == 1) {
            path.addRect(toView(rects[0]), Path.Direction.CW)
            return path
        }
        for (r in rects) {
            val part = Path().apply { addRect(toView(r), Path.Direction.CW) }
            path.op(part, Path.Op.UNION)
        }
        return path
    }

    private fun linesOf(group: List<AnnotationEntity>) =
        TextSelection.join(group.map { RectF(it.left, it.top, it.right, it.bottom) })

    /** Paint colour for a highlight group under the current mode/opacity. Cached per rebuild. */
    private fun highlightPaintColor(baseColor: Int, useMultiply: Boolean): Int =
        if (useMultiply) {
            // Blend toward white based on the opacity slider so MULTIPLY yields a crisp,
            // vibrant highlight while text underneath stays pitch black.
            val t = (highlightAlpha / 255f).coerceIn(0.3f, 1f)
            val r = (255 - ((255 - Color.red(baseColor)) * t)).toInt()
            val g = (255 - ((255 - Color.green(baseColor)) * t)).toInt()
            val b = (255 - ((255 - Color.blue(baseColor)) * t)).toInt()
            Color.rgb(r, g, b)
        } else {
            Color.argb(highlightAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        }

    /** Rebuilds every cached path/colour from the current data at the current size. */
    private fun rebuildPaths() {
        pathsDirty = false
        if (width <= 0 || height <= 0) {
            pathsDirty = true
            return
        }
        pageDestRect.set(0f, 0f, width.toFloat(), height.toFloat())
        val useMultiply = readingMode != ReadingMode.INVERTED_DARK

        val paths = ArrayList<Path>(highlightGroups.size)
        val colors = ArrayList<Int>(highlightGroups.size)
        val active = mutableListOf<Path>()
        for (group in highlightGroups) {
            val path = unionPath(linesOf(group))
            paths.add(path)
            colors.add(highlightPaintColor(parseColorCached(group.first().colorHex), useMultiply))
            if (group.any { it.id == activeAnnotationId }) active.add(path)
        }
        cachedHighlightPaths = paths
        cachedHighlightPaintColors = colors
        cachedActivePaths = active
        cachedCommentAnchors = highlightGroups.mapNotNull { group ->
            if (group.none { it.note.isNotBlank() }) null
            else {
                val first = linesOf(group).first()
                Triple(first.right * width, first.top * height, group.any { it.id == activeAnnotationId })
            }
        }

        cachedSearchViewRects = searchRects.map { (r, current) ->
            RectF(r.left * width, r.top * height, r.right * width, r.bottom * height) to current
        }
        rebuildSelectionCache()
    }

    /** Selection overlay + the two handle word-rects, at the current size. */
    private fun rebuildSelectionCache() {
        if (selEndIdx < selStartIdx || pageWords.isEmpty()) {
            cachedSelectionLines = emptyList()
            cachedSelectionPath = null
            startWordViewRect = null
            endWordViewRect = null
            return
        }
        val start = selStartIdx.coerceIn(0, pageWords.lastIndex)
        val end = selEndIdx.coerceIn(start, pageWords.lastIndex)
        cachedSelectionLines = TextSelection.lineRects(pageWords, start, end)
        cachedSelectionPath = if (width > 0 && height > 0) unionPath(cachedSelectionLines) else null
        // Handles anchor to the edge WORD's own box, not the joined line box: the joined box
        // is stretched halfway into the next line, which made the caret bars visibly taller
        // than the selected text (and taller still next to formulas with mixed symbol sizes).
        startWordViewRect = TextSelection.handleWordRect(pageWords, start)?.let { toView(it) }
        endWordViewRect = TextSelection.handleWordRect(pageWords, end)?.let { toView(it) }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pathsDirty) rebuildPaths()
        val bmp = bitmap
        val useMultiply = readingMode != ReadingMode.INVERTED_DARK

        // No full-screen saveLayer: the bitmap is drawn first and completely covers the view,
        // so MULTIPLY highlights blend against its pixels directly. The old saveLayer allocated
        // a full-size offscreen buffer on every frame (scroll/pinch jank).
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, null, pageDestRect, bitmapPaint)
        } else {
            canvas.drawColor(bgColor)
        }

        // Highlights with Acrobat-style MULTIPLY blending (keeps text pitch black underneath)
        if (cachedHighlightPaths.isNotEmpty()) {
            highlightPaint.xfermode = if (useMultiply) multiplyXfer else null
            for (i in cachedHighlightPaths.indices) {
                highlightPaint.color = cachedHighlightPaintColors.getOrElse(i) { Color.YELLOW }
                canvas.drawPath(cachedHighlightPaths[i], highlightPaint)
            }
            highlightPaint.xfermode = null
        }

        // Highlight drag preview (same MULTIPLY treatment)
        dragRect?.let { r ->
            val baseColor = parseColorCached(activeHighlightColorHex)
            previewPaint.xfermode = if (useMultiply) multiplyXfer else null
            previewPaint.color = if (useMultiply) {
                Color.rgb(Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            } else {
                Color.argb(highlightAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            }
            canvas.drawRoundRect(r, dp(2.5f), dp(2.5f), previewPaint)
            previewPaint.xfermode = null
        }

        // Blue outline around the whole active highlight
        for (path in cachedActivePaths) {
            canvas.drawPath(path, activeHighlightStrokePaint)
        }

        // Search match boxes
        for ((r, isCurrent) in cachedSearchViewRects) {
            searchPaint.color = if (isCurrent) searchCurrentColor else searchOtherColor
            canvas.drawRoundRect(r, dp(2f), dp(2f), searchPaint)
        }

        // Sticky note speech bubbles drawn on top (clean crisp yellow + dashed blue ring when selected)
        for (ann in annotations) {
            if (ann.isStickyNote) {
                val isDragged = draggingNoteAnn?.id == ann.id
                val bx = if (isDragged) dragNoteX * width else ann.left * width
                val by = if (isDragged) dragNoteY * height else ann.top * height
                drawNoteBubble(canvas, bx, by, selected = isDragged || ann.id == activeAnnotationId)
            }
        }
        for ((x, y, selected) in cachedCommentAnchors) {
            drawNoteBubble(canvas, x, y, selected = selected, scale = 0.72f)
        }

        cachedSelectionPath?.let { path ->
            canvas.drawPath(path, selectPaint)
            startWordViewRect?.let { drawHandle(canvas, it, isStart = true) }
            endWordViewRect?.let { drawHandle(canvas, it, isStart = false) }
        }

        // Pending comment icon (draggable anywhere before saving!)
        pendingNotePoint?.let { (nx, ny) ->
            val bx = if (draggingPendingNote) dragNoteX * width else nx * width
            val by = if (draggingPendingNote) dragNoteY * height else ny * height
            drawNoteBubble(canvas, bx, by, selected = true)
        }
    }

    companion object {
        private val COLOR_DARK_BG = Color.parseColor("#181A1F")
    }

    private fun handleRadius() = dp(8f) / zoomScale().coerceAtLeast(1f)

    /**
     * Caret bar + teardrop for one selection end. [wordView] is the edge word's own box in
     * view coordinates, so the bar spans exactly that word's height (top..bottom) — never the
     * height of its whole (joined) line. The drop sits just below the bar's foot, pointing at
     * the caret, with a white outline so it stays visible over yellow highlights/dark text.
     */
    private fun drawHandle(canvas: Canvas, wordView: RectF, isStart: Boolean) {
        val zoom = zoomScale().coerceAtLeast(1f)
        val r = dp(8f) / zoom
        val edgeX = if (isStart) wordView.left else wordView.right
        val barHalfW = (dp(1.5f) / zoom).coerceAtLeast(r * 0.16f)
        // The bar: exactly the selected edge word's height.
        canvas.drawRect(edgeX - barHalfW, wordView.top, edgeX + barHalfW, wordView.bottom, handlePaint)
        // Teardrop drop overlapping the foot of the bar, offset outward/down.
        val out = if (isStart) -1f else 1f
        val cx = edgeX + out * r * 0.72f
        val cy = wordView.bottom + r * 0.72f
        canvas.drawCircle(cx, cy, r, handlePaint)
        handleOutlinePaint.strokeWidth = dp(1.3f) / zoom
        canvas.drawCircle(cx, cy, r, handleOutlinePaint)
    }

    /** Distance from the finger to a handle's drop or caret. [wordView] is in view coords. */
    private fun handleDistance(x: Float, y: Float, wordView: RectF, isStart: Boolean): Float {
        val r = handleRadius()
        val edge = if (isStart) wordView.left else wordView.right
        val cx = edge + (if (isStart) -1f else 1f) * r * 0.72f
        val cy = wordView.bottom + r * 0.72f
        return minOf(hypot(x - cx, y - cy), hypot(x - edge, y - wordView.centerY()))
    }

    /** Recomputes grab offsets from a touch point against the moving edge's current word. */
    private fun reanchorGrab(touchX: Float, touchY: Float) {
        val idx = if (draggingIsStart) selStartIdx else selEndIdx
        val wordView = (if (draggingIsStart) startWordViewRect else endWordViewRect) ?: return
        if (idx < 0 || pageWords.isEmpty()) return
        grabDx = touchX - (if (draggingIsStart) wordView.left else wordView.right)
        grabDy = touchY - wordView.centerY()
    }

    private fun startHandleDrag(event: MotionEvent): Boolean {
        val startRect = startWordViewRect ?: return false
        val endRect = endWordViewRect ?: return false
        if (selStartIdx < 0 || selEndIdx < selStartIdx) return false
        val toStart = handleDistance(event.x, event.y, startRect, true)
        val toEnd = handleDistance(event.x, event.y, endRect, false)
        if (minOf(toStart, toEnd) > dp(26f) / zoomScale().coerceAtLeast(1f)) return false
        val isStart = toStart < toEnd
        draggingIsStart = isStart
        // Remember where the finger is relative to the text, so the selection does not jump
        val edgeRect = if (isStart) startRect else endRect
        grabDx = event.x - (if (isStart) edgeRect.left else edgeRect.right)
        grabDy = event.y - edgeRect.centerY()
        fixedIdx = if (isStart) selEndIdx else selStartIdx
        draggingHandle = true
        // Zoom the page into the handle so the word being grabbed is easy to see. If the host
        // actually started a zoom animation, hold selection updates (re-anchoring the grab
        // offset) until it lands, otherwise the changing scale would make the caret jump.
        val zoomStarted = onHandleDragStarted?.invoke(event.rawX, event.rawY) == true
        if (zoomStarted) {
            reanchoringForZoom = true
            removeCallbacks(reanchorRunnable)
            postDelayed(reanchorRunnable, 320L)
        }
        return true
    }

    private fun dragHandle(event: MotionEvent) {
        if (reanchoringForZoom) {
            reanchorGrab(event.x, event.y)
            return
        }
        val index = TextSelection.nearestWord(
            pageWords,
            (event.x - grabDx) / width.coerceAtLeast(1),
            (event.y - grabDy) / height.coerceAtLeast(1),
            height.toFloat() / width.coerceAtLeast(1)
        )
        if (index < 0) return
        val start = minOf(index, fixedIdx)
        val end = maxOf(index, fixedIdx)
        if (start == selStartIdx && end == selEndIdx) return
        selStartIdx = start
        selEndIdx = end
        rebuildSelectionCache()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
        onSelectionRangeChanged?.invoke(start, end)
        emitSelection()
    }

    /** Drops any half-finished gesture, including a pending long press. */
    private fun cancelGesture(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        longPressDetector.onTouchEvent(cancel)
        cancel.recycle()
        draggingHandle = false
        reanchoringForZoom = false
        removeCallbacks(reanchorRunnable)
        draggingNoteAnn = null
        draggingPendingNote = false
        dragRect = null
        parent?.requestDisallowInterceptTouchEvent(false)
        invalidate()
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount == 1 &&
            (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE)
        ) {
            lastTouchX = event.x
            lastTouchY = event.y
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            multiTouch = false
            tapHandled = false
        }
        // A second finger means pinch zoom: cancel everything, keep the current selection
        if (event.pointerCount > 1) {
            if (!multiTouch) {
                multiTouch = true
                cancelGesture(event)
            }
            return true
        }
        if (multiTouch) return true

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

        // 1. Selection handles
        if (event.actionMasked == MotionEvent.ACTION_DOWN && startHandleDrag(event)) {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        if (draggingHandle) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> dragHandle(event)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasReanchoring = reanchoringForZoom
                    draggingHandle = false
                    reanchoringForZoom = false
                    removeCallbacks(reanchorRunnable)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    // If the finger lifted mid-zoom-animation the grab was never applied;
                    // settle offsets once so a final emit uses the landed scale.
                    if (wasReanchoring) reanchorGrab(lastTouchX, lastTouchY)
                    emitSelection()
                }
                else -> Unit
            }
            return true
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
                    // A cancelled drag (system/pinch takeover) must not create a highlight
                    if (event.actionMasked == MotionEvent.ACTION_UP && finalRect != null && finalRect.width() > dp(10f) && finalRect.height() > dp(8f) && width > 0 && height > 0) {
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
                        tapHandled = true
                        onSelectionCleared?.invoke()
                        return true
                    }
                    val quick = event.eventTime - event.downTime < 400L
                    if (quick && width > 0 && height > 0 &&
                        onLinkTap?.invoke(event.x / width, event.y / height) == true
                    ) {
                        tapHandled = true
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
