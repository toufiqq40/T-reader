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
    private val onSelectionDragStateChanged: (dragging: Boolean) -> Unit = {}
) : RecyclerView.Adapter<PdfPageAdapter.PageHolder>() {

    init {
        setHasStableIds(true)
    }

    // Attached holders, so appearance changes (opacity slider ticks, reading mode, highlight
    // colour, active annotation) repaint the visible pages in place instead of
    // notifyDataSetChanged() + full rebind (which cancelled every in-flight page render).
    private val attachedHolders = mutableSetOf<PageHolder>()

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
        if (page in 0 until itemCount) notifyItemChanged(page)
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
            notifyDataSetChanged()
        }
    }

    /** Rotation/resize: holders rebind with their new measured width on the next bind. */
    fun refreshForSize() {
        notifyDataSetChanged()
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

    private var activeSelPage: Int = -1
    private var activeSelWords: List<WordToken> = emptyList()
    private var activeSelRange: Pair<Int, Int>? = null

    private var annotationsByPage: Map<Int, List<AnnotationEntity>> = emptyMap()
    // Highlight groups are computed once per annotations change (not sorted/grouped again on
    // every page bind while scrolling).
    private var highlightGroupsByPage: Map<Int, List<List<AnnotationEntity>>> = emptyMap()
    private var matchesByPage: Map<Int, List<Pair<RectF, Boolean>>> = emptyMap()

    fun setWordSelection(pageIndex: Int, words: List<WordToken>, startIdx: Int, endIdx: Int) {
        val oldPage = activeSelPage
        activeSelPage = pageIndex
        activeSelWords = words
        activeSelRange = startIdx to endIdx
        if (oldPage >= 0 && oldPage != pageIndex) notifyPageChanged(oldPage)
        notifyPageChanged(pageIndex)
    }

    fun clearSelection() {
        val oldPage = activeSelPage
        activeSelPage = -1
        activeSelWords = emptyList()
        activeSelRange = null
        if (oldPage >= 0) notifyPageChanged(oldPage)
    }

    fun setAnnotations(all: List<AnnotationEntity>) {
        val newByPage = all.groupBy { it.pageIndex }
        // Only pages whose annotations actually changed get rebound (the old code rebound
        // every visible page on every Room emission).
        val changed = (annotationsByPage.keys + newByPage.keys).filter { annotationsByPage[it] != newByPage[it] }
        annotationsByPage = newByPage
        highlightGroupsByPage = TextSelection.groupHighlights(all.filter { !it.isStickyNote })
            .groupBy { group -> group.first().pageIndex }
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
            pv.onSelectionRangeChanged = { start, end ->
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && pos == activeSelPage) activeSelRange = start to end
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
            renderJob?.cancel()
            renderJob = null
        }

        fun bind(pageIndex: Int) {
            renderJob?.cancel()
            val pv = binding.pageView
            pv.highlightMode = highlightMode
            pv.commentPlacementMode = commentPlacementMode
            pv.activeHighlightColorHex = activeHighlightColorHex

            val pageAnns = annotationsByPage[pageIndex].orEmpty()
            val pageMatches = matchesByPage[pageIndex].orEmpty()
            val pageGroups = highlightGroupsByPage[pageIndex].orEmpty()
            val isSelPage = pageIndex == activeSelPage
            val notePoint = pendingNote?.takeIf { it.first == pageIndex }?.let { it.second to it.third }
            val estAspect = engine.getEstimatedAspect(pageIndex)
            // Size to the page's own measured width (correct after rotation/fold/resize),
            // scaled by the settled zoom factor. The page holding the active selection renders
            // at loupe magnification so the drag loupe (2.3x) draws from a sharp bitmap.
            val targetW = targetWidthFor(pv.width, if (isSelPage) maxOf(zoomFactor, 2.3f) else zoomFactor)

            val exact = engine.getCachedBitmap(pageIndex, targetW)
            val fallback = exact ?: engine.getBestCachedBitmap(pageIndex, targetW)

            pv.setPageData(
                fallback, estAspect, readingMode, opacityPct, pageAnns, activeAnnotationId,
                pageMatches,
                if (isSelPage) activeSelWords else emptyList(),
                if (isSelPage) activeSelRange else null,
                notePoint,
                pageGroups
            )

            if (exact == null) {
                renderJob = scope.launch {
                    try {
                        pv.setBitmap(engine.renderPage(pageIndex, targetW))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Damaged page: leave it blank instead of crashing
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
