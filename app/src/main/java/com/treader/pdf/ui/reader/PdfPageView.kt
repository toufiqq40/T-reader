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
    // Magnifier loupe anchor (view coords): the point the moving caret is targeting. Set on
    // handle grab and updated on every drag move; drawn by drawLoupe() while dragging.
    private var loupeAnchorX = 0f
    private var loupeAnchorY = 0f
    private val loupeRect = RectF()
    // Long-press selection gesture state. Acrobat behaviour: the moment a long-pressed word's
    // selection lands while the finger is still down, the nearest handle drag begins, so the
    // user can keep sliding to extend the selection. Releasing the finger after a long press
    // must NOT be treated as a "tap away" that clears the selection.
    private var gestureLongPressed = false
    private var fingerDown = false
    private var lastFingerX = 0f
    private var lastFingerY = 0f
    private var pendingLongPressDrag = false
    private var loupeActive = false
    // Cross-page selection: true when this page's slice belongs to a multi-page selection.
    // Handle grabs then go straight to the host (activity) drag, which owns the finger
    // across pages; the local drag below only runs for single-page selections.
    private var selectionGlobal = false
    private var showStartHandle = true
    private var showEndHandle = true
    // Loupe driven externally by the host during a cross-page handle drag (page-normalized).
    private var externalLoupeActive = false
    private var externalLoupeNx = 0f
    private var externalLoupeNy = 0f
    // Edge-crossing latch during a local handle drag: null = inside, true = past the bottom
    // edge (next page), false = past the top edge (previous page).
    private var crossedEdgeForward: Boolean? = null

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
    private val handlePath = Path()
    private val loupeTailPath = Path()
    private val loupeClipPath = Path()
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
        color = Color.parseColor("#2680EB")
        style = Paint.Style.STROKE
    }
    private val searchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 45, 140, 255)
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2D7FF9") }
    private val loupeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F7F8FA")
    }
    private val loupeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#23262D")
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
    /** Fired when a selection handle grab starts/stops, so the host can hide/show its popup. */
    var onSelectionDragStateChanged: ((dragging: Boolean) -> Unit)? = null
    /** Live (isStart, fixedIdx, index) while a local handle drag moves within this page. */
    var onHandleDragPoint: ((isStart: Boolean, fixedIdx: Int, index: Int) -> Unit)? = null
    /**
     * The finger target left this page's bounds during a local drag: the host should take
     * over the gesture and continue the selection on the neighbouring page. [forward] means
     * past the bottom edge (next page); grab offsets are page-normalized.
     */
    var onHandleCrossedEdge: ((forward: Boolean, isStart: Boolean, fixedIdx: Int, index: Int, grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float) -> Unit)? = null
    /** A handle of a multi-page selection was grabbed; the host owns this drag. */
    var onGlobalHandleGrabbed: ((isStart: Boolean, grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float) -> Unit)? = null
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
                gestureLongPressed = true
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
                pendingLongPressDrag = true
                onLongPressSelect?.invoke(
                    (e.x / width).coerceIn(0f, 1f),
                    (e.y / height).coerceIn(0f, 1f)
                )
            }
        }
    )

    /** The bitmap currently shown, used to keep the page visible during a sharper re-render. */
    fun currentBitmap(): Bitmap? = bitmap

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
        highlightGroupsOverride: List<List<AnnotationEntity>>? = null,
        showStartHandle: Boolean = true,
        showEndHandle: Boolean = true,
        selectionGlobal: Boolean = false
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
            if (!draggingHandle) {
                selStartIdx = selectedRange.first.coerceIn(0, words.lastIndex)
                selEndIdx = selectedRange.second.coerceIn(selStartIdx, words.lastIndex)
            } else {
                // Rebind mid handle-drag (e.g. the long-press word list arriving while the
                // user is already sliding): keep the live drag range, just clamp it.
                selStartIdx = selStartIdx.coerceIn(0, words.lastIndex)
                selEndIdx = selEndIdx.coerceIn(selStartIdx, words.lastIndex)
            }
        } else if (!draggingHandle) {
            selStartIdx = -1
            selEndIdx = -1
        }
        pendingNotePoint = pendingNote
        this.showStartHandle = showStartHandle
        this.showEndHandle = showEndHandle
        this.selectionGlobal = selectionGlobal

        pathsDirty = true
        rebuildSelectionCache()
        // Long-press slide (Acrobat): if the finger is still down from the press that
        // requested this selection, go straight into handle-drag mode at the nearer caret.
        if (pendingLongPressDrag && fingerDown && !draggingHandle && selStartIdx >= 0) {
            pendingLongPressDrag = false
            beginHandleDragFromFinger()
        }
        if (aspectChanged) requestLayout()
        invalidate()
    }

    /**
     * Updates only the selection slice (no bitmap/annotation rebind) so the host can follow a
     * cross-page handle drag frame by frame without cancelling page renders.
     */
    fun updateSelectionSlice(
        words: List<WordToken>,
        range: Pair<Int, Int>?,
        showStart: Boolean,
        showEnd: Boolean,
        global: Boolean
    ) {
        pageWords = words
        showStartHandle = showStart
        showEndHandle = showEnd
        selectionGlobal = global
        if (range != null && words.isNotEmpty()) {
            selStartIdx = range.first.coerceIn(0, words.lastIndex)
            selEndIdx = range.second.coerceIn(selStartIdx, words.lastIndex)
        } else {
            selStartIdx = -1
            selEndIdx = -1
        }
        rebuildSelectionCache()
        invalidate()
    }

    /** Shows/hides the externally driven loupe (cross-page drags are owned by the host). */
    fun setExternalLoupe(nx: Float, ny: Float, active: Boolean) {
        externalLoupeActive = active
        externalLoupeNx = nx
        externalLoupeNy = ny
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

    // No join(): bands hug each line's glyphs with the inter-line gap showing, Acrobat-style.
    private fun linesOf(group: List<AnnotationEntity>) =
        group.map { RectF(it.left, it.top, it.right, it.bottom) }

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
            paths.add(unionPath(linesOf(group)))
            colors.add(highlightPaintColor(parseColorCached(group.first().colorHex), useMultiply))
            // One outline around the whole tapped highlight: lines are joined first so
            // the stroke follows a single contour, not a box per line.
            if (group.any { it.id == activeAnnotationId }) {
                active.add(unionPath(TextSelection.join(linesOf(group))))
            }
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
        // Intermediate pages of a multi-page selection show the band but no handles: the two
        // grips live only on the pages holding the selection's endpoints.
        startWordViewRect = if (showStartHandle) TextSelection.handleWordRect(pageWords, start)?.let { toView(it) } else null
        endWordViewRect = if (showEndHandle) TextSelection.handleWordRect(pageWords, end)?.let { toView(it) } else null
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

        // Single outline around the tapped highlight (Acrobat-style selection frame)
        if (cachedActivePaths.isNotEmpty()) {
            activeHighlightStrokePaint.strokeWidth = dp(2f) / zoomScale().coerceAtLeast(1f)
            for (path in cachedActivePaths) canvas.drawPath(path, activeHighlightStrokePaint)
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

        // Acrobat-style magnifier loupe while a handle is being dragged (only once moving)
        if ((draggingHandle && loupeActive) || externalLoupeActive) drawLoupe(canvas)

        // Pending comment icon (draggable anywhere before saving!)
        pendingNotePoint?.let { (nx, ny) ->
            val bx = if (draggingPendingNote) dragNoteX * width else nx * width
            val by = if (draggingPendingNote) dragNoteY * height else ny * height
            drawNoteBubble(canvas, bx, by, selected = true)
        }
    }

    companion object {
        private val COLOR_DARK_BG = Color.parseColor("#000000")
        private const val LOUPE_MAGNIFY = 2.3f
    }

    /**
     * Android-native selection handle: a teardrop whose POINT touches the caret at the
     * bottom of the line and whose round bulb hangs below/outward (start handle bulb
     * down-left, end handle bulb down-right) — the shape Android's own text selection
     * uses. Total size follows the edge word at 1x but is screen-constant capped, so at
     * high zoom it stays finger-sized. The returned rect encloses tip + bulb.
     */
    private class AndroidHandle(
        val rect: RectF,
        val tipX: Float,
        val tipY: Float,
        val centerX: Float,
        val centerY: Float,
        val radius: Float
    )

    private fun androidHandle(wordView: RectF, isStart: Boolean): AndroidHandle {
        val zoom = zoomScale().coerceAtLeast(1f)
        val caretX = if (isStart) wordView.left else wordView.right
        // Point at the line's bottom edge (the caret), bulb hanging below it like Android.
        val tipY0 = wordView.bottom - dp(1f) / zoom
        val h = (wordView.height() * 1.05f).coerceIn(dp(25f) / zoom, dp(36f) / zoom)
        val w = (h * 0.82f).coerceIn(dp(21f) / zoom, dp(30f) / zoom)
        val radius = w / 2f
        val outward = if (isStart) -1f else 1f
        var tipX = caretX
        var tipY = tipY0
        var centerX = caretX + outward * w * 0.30f
        var centerY = tipY0 + h * 0.52f
        var left = minOf(tipX, centerX - radius)
        var right = maxOf(tipX, centerX + radius)
        var top = tipY
        var bottom = centerY + radius
        if (width > 0) {
            val minLeft = dp(1f) / zoom
            val maxRight = width - minLeft
            var dx = 0f
            if (left < minLeft) dx = minLeft - left
            else if (right > maxRight) dx = maxRight - right
            if (dx != 0f) {
                tipX += dx; centerX += dx; left += dx; right += dx
            }
        }
        if (height > 0 && bottom > height) {
            val dy = height - bottom
            tipY += dy; centerY += dy; top += dy; bottom = height.toFloat()
        }
        return AndroidHandle(RectF(left, top, right, bottom), tipX, tipY, centerX, centerY, radius)
    }

    private fun handleBlockRect(wordView: RectF, isStart: Boolean): RectF =
        androidHandle(wordView, isStart).rect

    private fun drawHandle(canvas: Canvas, wordView: RectF, isStart: Boolean) {
        val handle = androidHandle(wordView, isStart)
        val dx = handle.centerX - handle.tipX
        val dy = handle.centerY - handle.tipY
        val len = hypot(dx, dy).coerceAtLeast(0.001f)
        val dirX = dx / len
        val dirY = dy / len
        val perpX = -dirY
        val perpY = dirX
        // Chord inside the bulb; tip + chord + circle merge into one smooth teardrop
        // pointing up at the caret (Android style), bulb below/outward.
        val chordX = handle.centerX + dirX * handle.radius * 0.22f
        val chordY = handle.centerY + dirY * handle.radius * 0.22f
        val p1x = chordX + perpX * handle.radius * 0.74f
        val p1y = chordY + perpY * handle.radius * 0.74f
        val p2x = chordX - perpX * handle.radius * 0.74f
        val p2y = chordY - perpY * handle.radius * 0.74f
        val tip = handlePath.apply {
            rewind()
            moveTo(handle.tipX, handle.tipY)
            lineTo(p1x, p1y)
            lineTo(p2x, p2y)
            close()
        }
        canvas.drawPath(tip, handlePaint)
        canvas.drawCircle(handle.centerX, handle.centerY, handle.radius, handlePaint)
    }

    /** Distance from the finger to a handle's block or caret. [wordView] is in view coords. */
    private fun handleDistance(x: Float, y: Float, wordView: RectF, isStart: Boolean): Float {
        val rect = handleBlockRect(wordView, isStart)
        val dx = maxOf(rect.left - x, x - rect.right, 0f)
        val dy = maxOf(rect.top - y, y - rect.bottom, 0f)
        val edgeX = if (isStart) wordView.left else wordView.right
        return minOf(hypot(dx, dy), hypot(x - edgeX, y - wordView.bottom))
    }

    /**
     * Multi-page selection: a grab on whichever handle this page shows goes straight to the
     * host, which owns the finger across pages. Returns true when a handle was grabbed; the
     * caller then deliberately does NOT consume the DOWN so the RecyclerView/host receives
     * the stream.
     */
    private fun tryGlobalHandleGrab(event: MotionEvent): Boolean {
        if (selStartIdx < 0 || width <= 0) return false
        val threshold = dp(26f) / zoomScale().coerceAtLeast(1f)
        var bestIsStart = true
        var bestDist = Float.MAX_VALUE
        var bestRect: RectF? = null
        startWordViewRect?.let { r ->
            val d = handleDistance(event.x, event.y, r, true)
            if (d < bestDist) { bestDist = d; bestIsStart = true; bestRect = r }
        }
        endWordViewRect?.let { r ->
            val d = handleDistance(event.x, event.y, r, false)
            if (d < bestDist) { bestDist = d; bestIsStart = false; bestRect = r }
        }
        val rect = bestRect ?: return false
        if (bestDist > threshold) return false
        val grabDxPx = event.x - (if (bestIsStart) rect.left else rect.right)
        val grabDyPx = event.y - rect.centerY()
        // Cancel the pending long-press timer: this view will not see the rest of the stream.
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        longPressDetector.onTouchEvent(cancel)
        cancel.recycle()
        onGlobalHandleGrabbed?.invoke(
            bestIsStart,
            grabDxPx / width.coerceAtLeast(1),
            grabDyPx / height.coerceAtLeast(1),
            event.rawX, event.rawY
        )
        return true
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
        crossedEdgeForward = null
        loupeActive = false
        loupeAnchorX = if (isStart) edgeRect.left else edgeRect.right
        loupeAnchorY = edgeRect.centerY()
        onSelectionDragStateChanged?.invoke(true)
        return true
    }

    /**
     * Begins a handle drag at whichever caret the finger is closer to. Used when a long-press
     * selection lands while the finger is still down, so sliding extends the selection
     * immediately (Acrobat-style) instead of requiring lift + re-grab of a capsule.
     */
    private fun beginHandleDragFromFinger() {
        val startRect = startWordViewRect ?: return
        val endRect = endWordViewRect ?: return
        if (selStartIdx < 0 || selEndIdx < selStartIdx || width <= 0) return
        val isStart = TextSelection.isStartHandleNear(lastFingerX, startRect.left, endRect.right)
        draggingIsStart = isStart
        val edgeRect = if (isStart) startRect else endRect
        val caretX = if (isStart) edgeRect.left else edgeRect.right
        grabDx = lastFingerX - caretX
        grabDy = lastFingerY - edgeRect.centerY()
        fixedIdx = if (isStart) selEndIdx else selStartIdx
        draggingHandle = true
        crossedEdgeForward = null
        loupeActive = false
        loupeAnchorX = caretX
        loupeAnchorY = edgeRect.centerY()
        parent?.requestDisallowInterceptTouchEvent(true)
        onSelectionDragStateChanged?.invoke(true)
        invalidate()
    }

    private fun dragHandle(event: MotionEvent) {
        loupeActive = true
        val targetX = event.x - grabDx
        val targetY = event.y - grabDy
        // The loupe follows the finger target even while the caret stays on the same word.
        loupeAnchorX = targetX
        loupeAnchorY = targetY
        val index = TextSelection.nearestWord(
            pageWords,
            targetX / width.coerceAtLeast(1),
            targetY / height.coerceAtLeast(1),
            height.toFloat() / width.coerceAtLeast(1)
        )
        if (index < 0) {
            invalidate()
            return
        }
        // Finger target beyond this page's top/bottom edge: tell the host so it can take over
        // the drag and continue the selection on the neighbouring page (cross-page drag).
        // Checked before the unchanged-range return: at the edge the word stops changing,
        // which is exactly when the crossing must fire (latched, so it fires once per exit).
        val beyond = when {
            targetY > height + dp(28f) -> true
            targetY < -dp(28f) -> false
            else -> null
        }
        if (beyond != null && beyond != crossedEdgeForward) {
            crossedEdgeForward = beyond
            onHandleCrossedEdge?.invoke(
                beyond, draggingIsStart, fixedIdx, index,
                grabDx / width.coerceAtLeast(1), grabDy / height.coerceAtLeast(1),
                event.rawX, event.rawY
            )
        } else if (beyond == null) {
            crossedEdgeForward = null
        }
        val start = minOf(index, fixedIdx)
        val end = maxOf(index, fixedIdx)
        if (start == selStartIdx && end == selEndIdx) {
            invalidate()
            return
        }
        selStartIdx = start
        selEndIdx = end
        rebuildSelectionCache()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
        onSelectionRangeChanged?.invoke(start, end)
        onHandleDragPoint?.invoke(draggingIsStart, fixedIdx, index)
        emitSelection()
    }

    /**
     * Acrobat-style magnifier loupe shown while a handle is dragged: a rounded bubble offset
     * from the finger (above the caret, or below if there is no room above) drawing the page
     * bitmap magnified around the caret target, with the live selection overlay on top.
     * Size is screen-constant at any page zoom; content is magnified 2.3x relative to the page.
     */
    private fun drawLoupe(canvas: Canvas) {
        val zoom = zoomScale().coerceAtLeast(1f)
        val loupeW = dp(172f) / zoom
        val loupeH = dp(74f) / zoom
        val margin = dp(6f) / zoom
        val offset = dp(30f) / zoom
        val anchorX = (if (externalLoupeActive) externalLoupeNx * width.coerceAtLeast(1) else loupeAnchorX)
            .coerceIn(0f, width.toFloat())
        val anchorY = (if (externalLoupeActive) externalLoupeNy * height.coerceAtLeast(1) else loupeAnchorY)
            .coerceIn(0f, height.toFloat())
        val cx = anchorX.coerceIn(
            loupeW / 2f + margin,
            (width - loupeW / 2f - margin).coerceAtLeast(loupeW / 2f + margin)
        )
        val rawTop = anchorY - offset - loupeH
        val above = rawTop >= margin
        val top = TextSelection.loupeTop(anchorY, loupeH, offset, margin, height.toFloat())
        val left = cx - loupeW / 2f
        loupeRect.set(left, top, left + loupeW, top + loupeH)
        val radius = dp(10f) / zoom
        loupeBorderPaint.strokeWidth = dp(1.4f) / zoom

        // Bubble tail pointing at the caret (skipped when the caret is inside the loupe itself)
        val tailBaseY = if (above) top + loupeH else top
        val caretInside = anchorY > top && anchorY < top + loupeH
        if (!caretInside) {
            val tipX = anchorX.coerceIn(left + radius, left + loupeW - radius)
            val half = dp(8f) / zoom
            val tail = loupeTailPath.apply {
                rewind()
                moveTo(tipX, anchorY)
                lineTo(cx - half, tailBaseY)
                lineTo(cx + half, tailBaseY)
                close()
            }
            canvas.drawPath(tail, loupeBgPaint)
            canvas.drawPath(tail, loupeBorderPaint)
        }

        canvas.save()
        val clip = loupeClipPath.apply {
            rewind()
            addRoundRect(loupeRect, radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(clip)
        canvas.drawRect(loupeRect, loupeBgPaint)
        // Magnified page content around the caret target (anchor sits at 58% of loupe height)
        canvas.translate(cx, top + loupeH * 0.58f)
        canvas.scale(LOUPE_MAGNIFY, LOUPE_MAGNIFY)
        canvas.translate(-anchorX, -anchorY)
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, null, pageDestRect, bitmapPaint)
        }
        cachedSelectionPath?.let { canvas.drawPath(it, selectPaint) }
        canvas.restore()

        canvas.drawRoundRect(loupeRect, radius, radius, loupeBorderPaint)
    }

    /** Drops any half-finished gesture, including a pending long press. */
    private fun cancelGesture(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        longPressDetector.onTouchEvent(cancel)
        cancel.recycle()
        val wasDraggingHandle = draggingHandle
        draggingHandle = false
        crossedEdgeForward = null
        loupeActive = false
        fingerDown = false
        gestureLongPressed = false
        pendingLongPressDrag = false
        if (wasDraggingHandle) onSelectionDragStateChanged?.invoke(false)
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
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = false
                tapHandled = false
                fingerDown = true
                gestureLongPressed = false
                pendingLongPressDrag = false
                lastFingerX = event.x
                lastFingerY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                lastFingerX = event.x
                lastFingerY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fingerDown = false
                pendingLongPressDrag = false
            }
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
        if (event.actionMasked == MotionEvent.ACTION_DOWN && selectionGlobal && tryGlobalHandleGrab(event)) {
            // Host owns this drag across pages; do not consume the DOWN so the RecyclerView
            // (and the activity's drag listener) receives the stream.
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && startHandleDrag(event)) {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        if (draggingHandle) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> dragHandle(event)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    draggingHandle = false
                    crossedEdgeForward = null
                    loupeActive = false
                    gestureLongPressed = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onSelectionDragStateChanged?.invoke(false)
                    invalidate() // dismisses the loupe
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
                // Releasing after a long press is not a "tap away": Acrobat keeps the
                // selection (and its handles) when the finger lifts.
                val wasLongPress = gestureLongPressed
                gestureLongPressed = false
                if (abs(event.x - downTouchX) < dp(12f) && abs(event.y - downTouchY) < dp(12f)) {
                    val hit = hitTest(event.x, event.y)
                    if (hit != null) {
                        onAnnotationTapped?.invoke(hit)
                        return true
                    }
                    if (selStartIdx >= 0 && !wasLongPress) {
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
