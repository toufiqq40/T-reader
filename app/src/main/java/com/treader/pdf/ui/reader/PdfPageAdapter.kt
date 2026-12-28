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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PdfPageAdapter(
    private val engine: PdfRenderEngine,
    private val scope: CoroutineScope,
    private val targetWidth: Int,
    initialOpacityPct: Int,
    private val onHighlightCreated: (pageIndex: Int, rect: RectF) -> Unit,
    private val onSelectionDragged: (pageIndex: Int, rect: RectF) -> Unit,
    private val onCommentPlaced: (pageIndex: Int, nx: Float, ny: Float) -> Unit,
    private val onAnnotationTapped: (AnnotationEntity) -> Unit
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

    var selectMode: Boolean = false
        set(value) { field = value; notifyDataSetChanged() }

    var commentPlacementMode: Boolean = false
        set(value) { field = value; notifyDataSetChanged() }

    var activeHighlightColorHex: String = "#FFEA00"
        set(value) { field = value; notifyDataSetChanged() }

    var pendingNote: Triple<Int, Float, Float>? = null
        set(value) { field = value; notifyDataSetChanged() }

    private var activeSelection: Pair<Int, List<RectF>>? = null
    private var annotationsByPage: Map<Int, List<AnnotationEntity>> = emptyMap()
    private var matchesByPage: Map<Int, List<Pair<RectF, Boolean>>> = emptyMap()

    fun setSelection(pageIndex: Int, rects: List<RectF>) {
        activeSelection = pageIndex to rects
        notifyDataSetChanged()
    }

    fun clearSelection() {
        activeSelection = null
        notifyDataSetChanged()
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
            pv.selectMode = selectMode
            pv.commentPlacementMode = commentPlacementMode
            pv.activeHighlightColorHex = activeHighlightColorHex
            pv.onHighlightCreated = { rect -> onHighlightCreated(pageIndex, rect) }
            pv.onSelectionDragged = { rect -> onSelectionDragged(pageIndex, rect) }
            pv.onCommentPlaced = { nx, ny -> onCommentPlaced(pageIndex, nx, ny) }
            pv.onAnnotationTapped = onAnnotationTapped

            val pageAnns = annotationsByPage[pageIndex].orEmpty()
            val pageMatches = matchesByPage[pageIndex].orEmpty()
            val selBoxes = activeSelection?.takeIf { it.first == pageIndex }?.second.orEmpty()
            val notePoint = pendingNote?.takeIf { it.first == pageIndex }?.let { it.second to it.third }
            val estAspect = engine.getEstimatedAspect(pageIndex)

            val cached = engine.getCachedBitmap(pageIndex, targetWidth)
            pv.setPageData(cached, estAspect, readingMode, opacityPct, pageAnns, pageMatches, selBoxes, notePoint)

            if (cached == null) {
                renderJob = scope.launch {
                    val bmp = engine.renderPage(pageIndex, targetWidth)
                    pv.setPageData(bmp, estAspect, readingMode, opacityPct, pageAnns, pageMatches, selBoxes, notePoint)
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
