package com.treader.pdf.ui.reader

import android.graphics.RectF
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.databinding.ItemPdfPageBinding
import com.treader.pdf.pdf.PdfRenderEngine
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.RenderSizing
import com.treader.pdf.pdf.SearchMatch
import com.treader.pdf.pdf.WordToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PdfPageAdapter(
    private val engine: PdfRenderEngine,
    private val scope: CoroutineScope,
    private val baseWidth: Int,
    initialOpacityPct: Int,
    private val onHighlightCreated: (pageIndex: Int, rect: RectF) -> Unit,
    private val onLongPressSelect: (pageIndex: Int, nx: Float, ny: Float) -> Unit,
    private val onSelectionUpdated: (pageIndex: Int, text: String, lineRects: List<RectF>, noteAnchor: Pair<Float, Float>) -> Unit,
    private val onSelectionCleared: () -> Unit,
    private val onCommentPlaced: (pageIndex: Int, nx: Float, ny: Float) -> Unit,
    private val onCommentMoved: (AnnotationEntity, nx: Float, ny: Float) -> Unit,
    private val onPendingNoteMoved: (pageIndex: Int, nx: Float, ny: Float) -> Unit,
    private val onAnnotationTapped: (AnnotationEntity) -> Unit,
    private val onSingleTapCanvas: () -> Unit,
    private val onLinkTap: (pageIndex: Int, nx: Float, ny: Float) -> Boolean,
    private val zoomScale: () -> Float,
    private val onSelectionDragStateChanged: (dragging: Boolean) -> Unit = {},
    private val onSelectionCrossedEdge: (forward: Boolean, pageIndex: Int, isStart: Boolean, fixedIdx: Int, index: Int, grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float) -> Unit = { _, _, _, _, _, _, _, _, _ -> },
    private val onGlobalHandleGrab: (pageIndex: Int, isStart: Boolean, grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float) -> Unit = { _, _, _, _, _, _ -> },
    private val onFirstPageContent: (() -> Unit)? = null
) : RecyclerView.Adapter<PdfPageAdapter.PageHolder>() {

    init {
        setHasStableIds(true)
    }

    // Attached holders, so appearance changes (opacity slider ticks, reading mode, highlight
    // colour, active annotation) repaint the visible pages in place instead of
    // notifyDataSetChanged() + full rebind (which cancelled every in-flight page render).
    private val attachedHolders = mutableSetOf<PageHolder>()
    private var firstContentDelivered = false

    private fun deliverFirstContent() {
        if (firstContentDelivered) return
        firstContentDelivered = true
        onFirstPageContent?.invoke()
    }

    var readingMode: ReadingMode = ReadingMode.NORMAL
        set(value) {
            if (field == value) return
            field = value
            attachedHolders.forEach { it.pageView.setReadingAppearance(value, opacityPct) }
        }

    var opacityPct: Int = initialOpacityPct
        set(value) {
            if (field == value) return
            field = value
            attachedHolders.forEach { it.pageView.setReadingAppearance(readingMode, value) }
        }

    var highlightMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            attachedHolders.forEach { it.pageView.highlightMode = value; it.pageView.invalidate() }
        }

    var commentPlacementMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            attachedHolders.forEach { it.pageView.commentPlacementMode = value; it.pageView.invalidate() }
        }

    var activeHighlightColorHex: String = "#FFEA00"
        set(value) {
            if (field == value) return
            field = value
            attachedHolders.forEach { it.pageView.activeHighlightColorHex = value; it.pageView.invalidate() }
        }

    var pendingNote: Triple<Int, Float, Float>? = null
        set(value) {
            if (field == value) return
            val old = field
            field = value
            // Only the pages holding the old/new pending bubble need a rebind.
            old?.let { notifyPageChanged(it.first) }
            value?.let { notifyPageChanged(it.first) }
        }

    var activeAnnotationId: Long = -1L
        set(value) {
            if (field == value) return
            val oldPage = pageOfAnnotation(field)
            field = value
            val newPage = pageOfAnnotation(value)
            // Visible pages repaint in place; off-screen pages pick it up on bind.
            attachedHolders.forEach { it.pageView.setActiveAnnotationId(value) }
            if (attachedHolders.isEmpty()) {
                if (oldPage != null) notifyPageChanged(oldPage)
                if (newPage != null && newPage != oldPage) notifyPageChanged(newPage)
            }
        }

    private fun pageOfAnnotation(id: Long): Int? {
        if (id < 0L) return null
        for ((page, anns) in annotationsByPage) {
            if (anns.any { it.id == id }) return page
        }
        return null
    }

    private fun notifyPageChanged(page: Int) {
        if (page !in 0 until itemCount) return
        // An item change can detach/recreate a holder and cancel its native render. Update an
        // attached page in place instead; off-screen pages will bind when they become visible.
        val holder = attachedHolders.firstOrNull { it.bindingAdapterPosition == page }
        if (holder != null) holder.bind(page) else notifyItemChanged(page)
    }

    private var zoomFactor: Float = 1f
    private var lastBucketWidth: Int = baseWidth

    /**
     * Re-renders at the width actually needed for the settled zoom (layout width * scale,
     * quantised), so a 4x zoom gets a ~4x bitmap instead of upscaling a 2.5x one. Changes
     * under 8% are ignored so a pinch settling near a boundary does not thrash renders.
     */
    fun updateZoomResolution(scale: Float) {
        zoomFactor = scale
        val bucket = RenderSizing.widthFor(baseWidth, scale, PdfRenderEngine.MAX_RENDER_WIDTH)
        val delta = kotlin.math.abs(bucket - lastBucketWidth).toFloat() / lastBucketWidth.coerceAtLeast(1)
        if (delta > 0.08f) {
            lastBucketWidth = bucket
            // Rebind attached pages directly. notifyItemChanged()/notifyDataSetChanged() can
            // recycle a holder and cancel its native render, producing a blank-page flash.
            refreshAttachedPages()
        }
    }

    /** Rotation/resize or an overlay refresh, without throwing away visible page bitmaps. */
    fun refreshForSize() {
        refreshAttachedPages()
    }

    private fun refreshAttachedPages() {
        attachedHolders.toList().forEach { holder ->
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) holder.bind(position)
        }
    }

    private fun targetWidthFor(measuredPageWidth: Int, scale: Float = zoomFactor): Int {
        val base = measuredPageWidth.takeIf { it > 0 } ?: baseWidth
        return RenderSizing.widthFor(base, scale, PdfRenderEngine.MAX_RENDER_WIDTH)
    }

    /**
     * Screen (raw) coordinates of a normalized point on [pageIndex]'s page, or null if that
     * page is not currently attached. Used to anchor the floating selection popup.
     */
    fun selectionAnchorScreen(pageIndex: Int, nx: Float, ny: Float): Pair<Float, Float>? {
        val holder = attachedHolders.firstOrNull { it.bindingAdapterPosition == pageIndex } ?: return null
        val pv = holder.pageView
        if (pv.width <= 0 || pv.height <= 0) return null
        val loc = IntArray(2)
        pv.getLocationOnScreen(loc)
        val s = zoomScale.invoke().coerceAtLeast(1f)
        return (loc[0] + nx * pv.width * s) to (loc[1] + ny * pv.height * s)
    }

    /** One endpoint of the (possibly multi-page) selection: a word index on a page. */
    data class SelPoint(val page: Int, val index: Int)

    private class GlobalSel(
        var fixed: SelPoint,
        var focus: SelPoint,
        var focusIsStart: Boolean
    )

    /** The selected slice of one page, with its line boxes and text. */
    data class SelectionSlice(
        val page: Int,
        val words: List<WordToken>,
        val startIdx: Int,
        val endIdx: Int,
        val lines: List<RectF>,
        val text: String
    )

    private var globalSel: GlobalSel? = null

    /** Synchronous word lookup for a page (already-indexed pages answer instantly). */
    var wordsProvider: (Int) -> List<WordToken> = { emptyList() }

    /** True only after the engine has finished (or definitively skipped) indexing a page. */
    var wordReadyProvider: (Int) -> Boolean = { wordsProvider(it).isNotEmpty() }

    /** True while the activity drives a cross-page handle drag; local range reports pause. */
    var hostDragActive: Boolean = false

    private fun endpoints(sel: GlobalSel): Pair<SelPoint, SelPoint> {
        val a = sel.fixed
        val b = sel.focus
        return if (a.page < b.page || (a.page == b.page && a.index <= b.index)) a to b else b to a
    }

    fun orderedEndpoints(): Pair<SelPoint, SelPoint>? = globalSel?.let(::endpoints)

    private fun rangePagesOf(sel: GlobalSel): IntRange {
        val (a, b) = endpoints(sel)
        return a.page..b.page
    }

    private fun inSelectionRange(page: Int): Boolean {
        val sel = globalSel ?: return false
        return page in rangePagesOf(sel)
    }

    private fun sliceRangeFor(page: Int, sel: GlobalSel, words: List<WordToken>): Pair<Int, Int>? {
        if (words.isEmpty()) return null
        val (startPt, endPt) = endpoints(sel)
        if (page < startPt.page || page > endPt.page) return null
        val s = if (page == startPt.page) startPt.index.coerceIn(0, words.lastIndex) else 0
        val e = if (page == endPt.page) endPt.index.coerceIn(s, words.lastIndex) else words.lastIndex
        return s to e
    }

    private var annotationsByPage: Map<Int, List<AnnotationEntity>> = emptyMap()
    // Highlight groups are computed once per annotations change (not sorted/grouped again on
    // every page bind while scrolling).
    private var highlightGroupsByPage: Map<Int, List<List<AnnotationEntity>>> = emptyMap()
    private var matchesByPage: Map<Int, List<Pair<RectF, Boolean>>> = emptyMap()

    fun setWordSelection(pageIndex: Int, words: List<WordToken>, startIdx: Int, endIdx: Int) {
        val oldPages = globalSel?.let { rangePagesOf(it) }
        globalSel = GlobalSel(SelPoint(pageIndex, startIdx), SelPoint(pageIndex, endIdx), focusIsStart = true)
        // The initial words were just loaded through the text engine cache, so the provider
        // finds them on bind.
        if (oldPages != null) oldPages.forEach { if (it != pageIndex) notifyPageChanged(it) }
        notifyPageChanged(pageIndex)
    }

    fun clearSelection() {
        val oldPages = globalSel?.let { rangePagesOf(it) }
        globalSel = null
        oldPages?.forEach { notifyPageChanged(it) }
    }

    /** Installs a whole selection (used when a local drag crosses onto the next page). */
    fun setGlobalSelection(fixed: SelPoint, focus: SelPoint, focusIsStart: Boolean) {
        val oldPages = globalSel?.let { rangePagesOf(it) }
        globalSel = GlobalSel(fixed, focus, focusIsStart)
        syncSelectionViews(oldPages)
    }

    fun setGlobalFixed(point: SelPoint) {
        globalSel?.fixed = point
    }

    /** Moves the dragged endpoint; returns true when it actually changed. */
    fun setGlobalFocusIfChanged(point: SelPoint): Boolean {
        val sel = globalSel ?: return false
        if (sel.focus == point) return false
        val oldPages = rangePagesOf(sel)
        sel.focus = point
        syncSelectionViews(oldPages)
        return true
    }

    /**
     * Re-applies the current selection slice to attached holders (cheap: no rebind, no render
     * cancellation) so a cross-page drag updates every frame. Unattached pages pick the slice
     * up on their next bind.
     */
    private fun syncSelectionViews(oldPages: IntRange?) {
        val sel = globalSel
        val newPages = sel?.let { rangePagesOf(it) }
        val affected = HashSet<Int>()
        oldPages?.let { affected.addAll(it.toList()) }
        newPages?.let { affected.addAll(it.toList()) }
        for (page in affected) applySelectionToAttached(page)
    }

    private fun applySelectionToAttached(page: Int) {
        val holder = attachedHolders.firstOrNull { it.bindingAdapterPosition == page } ?: return
        val pv = holder.pageView
        val sel = globalSel
        if (sel == null) {
            pv.updateSelectionSlice(emptyList(), null, showStart = true, showEnd = true, global = false)
            return
        }
        val words = wordsProvider(page)
        val range = sliceRangeFor(page, sel, words)
        val (startPt, endPt) = endpoints(sel)
        pv.updateSelectionSlice(
            words, range,
            showStart = page == startPt.page,
            showEnd = page == endPt.page,
            global = startPt.page != endPt.page
        )
    }

    /** Refreshes one page's selection slice after its words finished loading. */
    fun refreshSelectionPage(page: Int) {
        if (attachedHolders.any { it.bindingAdapterPosition == page }) {
            applySelectionToAttached(page)
        } else if (inSelectionRange(page)) {
            notifyPageChanged(page)
        }
    }

    fun clearExternalLoupes() {
        attachedHolders.forEach { it.pageView.setExternalLoupe(0f, 0f, false) }
    }

    /** Live local-drag sync: the page view is authoritative until the host takes over. */
    fun updateLocalDragPoint(page: Int, isStart: Boolean, fixedIdx: Int, index: Int) {
        if (hostDragActive) return
        val sel = globalSel
        if (sel == null) {
            globalSel = GlobalSel(SelPoint(page, fixedIdx), SelPoint(page, index), isStart)
        } else {
            sel.fixed = SelPoint(page, fixedIdx)
            sel.focus = SelPoint(page, index)
            sel.focusIsStart = isStart
        }
    }

    /** Per-page slices of the whole selection, for copy/highlight/popup anchoring. */
    fun selectionSlices(): List<SelectionSlice> {
        val sel = globalSel ?: return emptyList()
        val (startPt, endPt) = endpoints(sel)
        val out = ArrayList<SelectionSlice>()
        for (page in startPt.page..endPt.page) {
            val words = wordsProvider(page)
            val range = sliceRangeFor(page, sel, words) ?: continue
            out.add(
                SelectionSlice(
                    page = page,
                    words = words,
                    startIdx = range.first,
                    endIdx = range.second,
                    lines = TextSelection.lineRects(words, range.first, range.second),
                    text = words.subList(range.first, range.second + 1).joinToString(" ") { it.text }
                )
            )
        }
        return out
    }

    /** First page inside the selection whose words are not loaded yet, or null. */
    fun selectionMissingWordsPage(): Int? {
        val sel = globalSel ?: return null
        val (a, b) = endpoints(sel)
        for (page in a.page..b.page) {
            if (!wordReadyProvider(page)) return page
        }
        return null
    }

    fun pageViewFor(page: Int): PdfPageView? =
        attachedHolders.firstOrNull { it.bindingAdapterPosition == page }?.pageView

    /**
     * The attached page under a raw screen point, with the point in page-normalized
     * coordinates (outside 0..1 when the finger is past the page's top/bottom edge, which is
     * what edge auto-scroll needs). Falls back to the vertically nearest attached page.
     */
    fun pageViewAtRaw(rawX: Float, rawY: Float): Triple<Int, PdfPageView, FloatArray>? {
        val s = zoomScale.invoke().coerceAtLeast(1f)
        var best: Triple<Int, PdfPageView, FloatArray>? = null
        var bestDist = Float.MAX_VALUE
        for (holder in attachedHolders) {
            val page = holder.bindingAdapterPosition
            if (page == RecyclerView.NO_POSITION) continue
            val pv = holder.pageView
            if (pv.width <= 0 || pv.height <= 0) continue
            val loc = IntArray(2)
            pv.getLocationOnScreen(loc)
            val nx = (rawX - loc[0]) / (pv.width * s).coerceAtLeast(1f)
            val ny = (rawY - loc[1]) / (pv.height * s).coerceAtLeast(1f)
            if (nx in 0f..1f && ny in 0f..1f) return Triple(page, pv, floatArrayOf(nx, ny))
            val distY = when {
                ny < 0f -> -ny
                ny > 1f -> ny - 1f
                else -> 0f
            }
            if (distY < bestDist) {
                bestDist = distY
                best = Triple(page, pv, floatArrayOf(nx, ny))
            }
        }
        return best
    }

    fun setAnnotations(all: List<AnnotationEntity>) {
        val newByPage = all.groupBy { it.pageIndex }
        // Only pages whose annotations actually changed get rebound (the old code rebound
        // every visible page on every Room emission).
        val changed = (annotationsByPage.keys + newByPage.keys).filter { annotationsByPage[it] != newByPage[it] }
        annotationsByPage = newByPage
        val groupsByPage = mutableMapOf<Int, MutableList<List<AnnotationEntity>>>()
        TextSelection.groupHighlights(all.filter { !it.isStickyNote }).forEach { group ->
            // A multi-page highlight is one logical group, but each page needs its own rows.
            group.groupBy { it.pageIndex }.forEach { (page, rows) ->
                groupsByPage.getOrPut(page) { mutableListOf() }.add(rows)
            }
        }
        highlightGroupsByPage = groupsByPage
        changed.forEach { notifyPageChanged(it) }
    }

    fun setSearchMatches(all: List<SearchMatch>, currentIndex: Int) {
        val map = mutableMapOf<Int, MutableList<Pair<RectF, Boolean>>>()
        all.forEachIndexed { idx, match ->
            map.getOrPut(match.pageIndex) { mutableListOf() }.add(match.rect to (idx == currentIndex))
        }
        val changed = (matchesByPage.keys + map.keys).filter { matchesByPage[it] != map[it] }
        matchesByPage = map
        changed.forEach { notifyPageChanged(it) }
    }

    override fun getItemId(position: Int): Long = position.toLong()

    inner class PageHolder(private val binding: ItemPdfPageBinding) :
        RecyclerView.ViewHolder(binding.root) {

        val pageView get() = binding.pageView
        private var renderJob: Job? = null
        private var refreshJob: Job? = null
        private var renderRequestId = 0L
        private var renderTargetWidth = -1
        private var boundPage = -1

        init {
            // Callbacks assigned once (reading the live position at call time) instead of
            // allocating nine new lambdas on every bind during scrolling.
            val pv = binding.pageView
            pv.onHighlightCreated = { rect ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onHighlightCreated(pos, rect)
            }
            pv.onLongPressSelect = { nx, ny ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onLongPressSelect(pos, nx, ny)
            }
            pv.onSelectionUpdated = { text, lines, pt ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onSelectionUpdated(pos, text, lines, pt)
            }
            pv.onSelectionCleared = onSelectionCleared
            pv.onHandleDragPoint = { isStart, fixedIdx, index ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) updateLocalDragPoint(pos, isStart, fixedIdx, index)
            }
            pv.onHandleCrossedEdge = { forward, isStart, fixedIdx, index, gnx, gny, rawX, rawY ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onSelectionCrossedEdge(forward, pos, isStart, fixedIdx, index, gnx, gny, rawX, rawY)
                }
            }
            pv.onGlobalHandleGrabbed = { isStart, gnx, gny, rawX, rawY ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onGlobalHandleGrab(pos, isStart, gnx, gny, rawX, rawY)
            }
            pv.onCommentPlaced = { nx, ny ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onCommentPlaced(pos, nx, ny)
            }
            pv.onCommentMoved = onCommentMoved
            pv.onPendingNoteMoved = { nx, ny ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onPendingNoteMoved(pos, nx, ny)
            }
            pv.onAnnotationTapped = onAnnotationTapped
            pv.onSingleTapCanvas = onSingleTapCanvas
            pv.onLinkTap = { nx, ny ->
                val pos = bindingAdapterPosition
                pos != RecyclerView.NO_POSITION && onLinkTap(pos, nx, ny)
            }
            pv.onSelectionDragStateChanged = onSelectionDragStateChanged
            pv.zoomScale = zoomScale
        }

        fun cancelRender() {
            // Cancellation is cooperative; native rendering can finish after this call. Invalidate
            // the request as well so its result cannot overwrite a newer page or width.
            renderRequestId++
            refreshJob?.cancel()
            refreshJob = null
            renderJob?.cancel()
            renderJob = null
        }

        private fun scheduleRenderRefresh(pageIndex: Int, activeJob: Job) {
            refreshJob?.cancel()
            refreshJob = scope.launch {
                activeJob.join()
                if (boundPage == pageIndex && renderJob === activeJob) {
                    refreshJob = null
                    bind(pageIndex)
                }
            }
        }

        fun bind(pageIndex: Int) {
            val pv = binding.pageView
            // A holder can be rebound for a sharper render or an overlay refresh. Keep its
            // current page visible until the replacement arrives; a recycled holder bound to a
            // different page must not retain the old document's bitmap.
            val retainedBitmap = if (boundPage == pageIndex) {
                pv.currentBitmap()?.takeIf { !it.isRecycled }
            } else null
            pv.highlightMode = highlightMode
            pv.commentPlacementMode = commentPlacementMode
            pv.activeHighlightColorHex = activeHighlightColorHex

            val pageAnns = annotationsByPage[pageIndex].orEmpty()
            val pageMatches = matchesByPage[pageIndex].orEmpty()
            val pageGroups = highlightGroupsByPage[pageIndex].orEmpty()
            val sel = globalSel
            val inSel = sel != null && inSelectionRange(pageIndex)
            val isSelPage = inSel
            val notePoint = pendingNote?.takeIf { it.first == pageIndex }?.let { it.second to it.third }
            val estAspect = engine.getEstimatedAspect(pageIndex)
            // Size to the page's own measured width (correct after rotation/fold/resize),
            // scaled by the settled zoom factor. The page holding the active selection renders
            // at loupe magnification so the drag loupe (2.3x) draws from a sharp bitmap.
            val targetW = targetWidthFor(pv.width, if (isSelPage) maxOf(zoomFactor, 2.3f) else zoomFactor)

            val exact = engine.getCachedBitmap(pageIndex, targetW)
            val fallback = exact
                ?: engine.getBestCachedBitmap(pageIndex, targetW)
                ?: retainedBitmap

            // A same-page rebind must not cancel the only render that can fill an empty view.
            // Let that render finish; if the zoom bucket changed, queue one follow-up bind after
            // it completes instead of repeatedly cancelling native work.
            val activeRender = renderJob?.takeIf { it.isActive }
            val keepActiveRender = boundPage == pageIndex && activeRender != null && exact == null
            if (!keepActiveRender) {
                cancelRender()
                boundPage = pageIndex
            }
            val requestId = renderRequestId

            val selWords = if (inSel) wordsProvider(pageIndex) else emptyList()
            val selRange = if (inSel && sel != null) sliceRangeFor(pageIndex, sel, selWords) else null
            val selEndpoints = sel?.let { endpoints(it) }
            pv.setPageData(
                fallback, estAspect, readingMode, opacityPct, pageAnns, activeAnnotationId,
                pageMatches,
                selWords,
                selRange,
                notePoint,
                pageGroups,
                showStartHandle = pageIndex == selEndpoints?.first?.page,
                showEndHandle = pageIndex == selEndpoints?.second?.page,
                selectionGlobal = selEndpoints != null && selEndpoints.first.page != selEndpoints.second.page
            )
            if (fallback != null && !fallback.isRecycled) deliverFirstContent()

            if (keepActiveRender) {
                activeRender?.let {
                    if (renderTargetWidth != targetW) scheduleRenderRefresh(pageIndex, it)
                }
                return
            }

            if (exact == null) {
                renderTargetWidth = targetW
                renderJob = scope.launch {
                    try {
                        val rendered = engine.renderPage(pageIndex, targetW)
                        if (requestId == renderRequestId && boundPage == pageIndex) {
                            val current = pv.currentBitmap()
                            // A queued sharper render must never be overwritten by an older,
                            // lower-resolution result. Keeping the sharper bitmap also avoids a
                            // visible resolution drop during a zoom settle.
                            if (current == null || current.isRecycled || rendered.width >= current.width) {
                                pv.setBitmap(rendered)
                            }
                            deliverFirstContent()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep an already visible page rather than replacing it with a blank.
                        // A first-time damaged page simply remains on its background.
                    } catch (_: OutOfMemoryError) {
                        engine.evictAll()
                    }
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder = PageHolder(
        ItemPdfPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: PageHolder, position: Int) = holder.bind(position)

    override fun onViewAttachedToWindow(holder: PageHolder) {
        super.onViewAttachedToWindow(holder)
        attachedHolders.add(holder)
    }

    override fun onViewDetachedFromWindow(holder: PageHolder) {
        attachedHolders.remove(holder)
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: PageHolder) {
        holder.cancelRender()
        attachedHolders.remove(holder)
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = engine.pageCount
}
