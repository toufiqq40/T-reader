package com.treader.pdf.ui.reader

import android.graphics.RectF
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.databinding.ItemPdfPageBinding
import com.treader.pdf.pdf.PdfRenderEngine
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.SearchMatch
import com.treader.pdf.pdf.WordToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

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
    private val zoomScale: () -> Float
) : RecyclerView.Adapter<PdfPageAdapter.PageHolder>() {

    init {
        setHasStableIds(true)
    }

    var readingMode: ReadingMode = ReadingMode.NORMAL
        set(value) { field = value; notifyDataSetChanged() }

    var opacityPct: Int = initialOpacityPct
        set(value) { field = value; notifyDataSetChanged() }

    var highlightMode: Boolean = false
        set(value) { field = value; notifyDataSetChanged() }

    var commentPlacementMode: Boolean = false
        set(value) { field = value; notifyDataSetChanged() }

    var activeHighlightColorHex: String = "#FFEA00"
        set(value) { field = value; notifyDataSetChanged() }

    var pendingNote: Triple<Int, Float, Float>? = null
        set(value) { field = value; notifyDataSetChanged() }

    var activeAnnotationId: Long = -1L
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    private var currentRenderWidth: Int = baseWidth

    /** Updates render resolution into discrete buckets so zoomed text stays razor-sharp without thrashing memory. */
    fun updateZoomResolution(scale: Float) {
        val bucket = when {
            scale <= 1.25f -> baseWidth
            scale <= 2.1f -> (baseWidth * 1.85f).roundToInt().coerceAtMost(PdfRenderEngine.MAX_RENDER_WIDTH)
            else -> (baseWidth * 2.5f).roundToInt().coerceAtMost(PdfRenderEngine.MAX_RENDER_WIDTH)
        }
        if (bucket != currentRenderWidth) {
            currentRenderWidth = bucket
            notifyDataSetChanged()
        }
    }

    private var activeSelPage: Int = -1
    private var activeSelWords: List<WordToken> = emptyList()
    private var activeSelRange: Pair<Int, Int>? = null

    private var annotationsByPage: Map<Int, List<AnnotationEntity>> = emptyMap()
    private var matchesByPage: Map<Int, List<Pair<RectF, Boolean>>> = emptyMap()

    fun setWordSelection(pageIndex: Int, words: List<WordToken>, startIdx: Int, endIdx: Int) {
        val oldPage = activeSelPage
        activeSelPage = pageIndex
        activeSelWords = words
        activeSelRange = startIdx to endIdx
        if (oldPage >= 0 && oldPage != pageIndex) notifyItemChanged(oldPage)
        notifyItemChanged(pageIndex)
    }

    fun clearSelection() {
        val oldPage = activeSelPage
        activeSelPage = -1
        activeSelWords = emptyList()
        activeSelRange = null
        if (oldPage >= 0) notifyItemChanged(oldPage)
    }

    fun setAnnotations(all: List<AnnotationEntity>) {
        annotationsByPage = all.groupBy { it.pageIndex }
        notifyDataSetChanged()
    }

    fun setSearchMatches(all: List<SearchMatch>, currentIndex: Int) {
        val map = mutableMapOf<Int, MutableList<Pair<RectF, Boolean>>>()
        all.forEachIndexed { idx, match ->
            map.getOrPut(match.pageIndex) { mutableListOf() }.add(match.rect to (idx == currentIndex))
        }
        matchesByPage = map
        notifyDataSetChanged()
    }

    override fun getItemId(position: Int): Long = position.toLong()

    inner class PageHolder(private val binding: ItemPdfPageBinding) :
        RecyclerView.ViewHolder(binding.root) {
        private var renderJob: Job? = null

        fun bind(pageIndex: Int) {
            renderJob?.cancel()
            val pv = binding.pageView
            pv.highlightMode = highlightMode
            pv.commentPlacementMode = commentPlacementMode
            pv.activeHighlightColorHex = activeHighlightColorHex
            pv.onHighlightCreated = { rect -> onHighlightCreated(pageIndex, rect) }
            pv.onLongPressSelect = { nx, ny -> onLongPressSelect(pageIndex, nx, ny) }
            pv.onSelectionUpdated = { text, lines, pt -> onSelectionUpdated(pageIndex, text, lines, pt) }
            pv.onSelectionCleared = onSelectionCleared
            pv.onSelectionRangeChanged = { start, end ->
                if (pageIndex == activeSelPage) activeSelRange = start to end
            }
            pv.onCommentPlaced = { nx, ny -> onCommentPlaced(pageIndex, nx, ny) }
            pv.onCommentMoved = onCommentMoved
            pv.onPendingNoteMoved = { nx, ny -> onPendingNoteMoved(pageIndex, nx, ny) }
            pv.onAnnotationTapped = onAnnotationTapped
            pv.onSingleTapCanvas = onSingleTapCanvas
            pv.onLinkTap = { nx, ny -> onLinkTap(pageIndex, nx, ny) }
            pv.zoomScale = zoomScale

            val pageAnns = annotationsByPage[pageIndex].orEmpty()
            val pageMatches = matchesByPage[pageIndex].orEmpty()
            val isSelPage = pageIndex == activeSelPage
            val notePoint = pendingNote?.takeIf { it.first == pageIndex }?.let { it.second to it.third }
            val estAspect = engine.getEstimatedAspect(pageIndex)
            val targetW = currentRenderWidth

            val exact = engine.getCachedBitmap(pageIndex, targetW)
            val fallback = exact ?: engine.getBestCachedBitmap(pageIndex, targetW)

            pv.setPageData(
                fallback, estAspect, readingMode, opacityPct, pageAnns, activeAnnotationId,
                pageMatches,
                if (isSelPage) activeSelWords else emptyList(),
                if (isSelPage) activeSelRange else null,
                notePoint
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

    override fun getItemCount(): Int = engine.pageCount
}
