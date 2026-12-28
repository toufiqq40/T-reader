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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PdfPageAdapter(
    private val engine: PdfRenderEngine,
    private val scope: CoroutineScope,
    private val targetWidth: Int,
    initialOpacityPct: Int,
    private val onHighlightCreated: (pageIndex: Int, rect: RectF) -> Unit,
    private val onLongPressSelect: (pageIndex: Int, nx: Float, ny: Float) -> Unit,
    private val onSelectionUpdated: (pageIndex: Int, text: String, lineRects: List<RectF>, noteAnchor: Pair<Float, Float>) -> Unit,
    private val onSelectionCleared: () -> Unit,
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

    var commentPlacementMode: Boolean = false
        set(value) { field = value; notifyDataSetChanged() }

    var activeHighlightColorHex: String = "#FFEA00"
        set(value) { field = value; notifyDataSetChanged() }

    var pendingNote: Triple<Int, Float, Float>? = null
        set(value) { field = value; notifyDataSetChanged() }

    private var activeSelPage: Int = -1
    private var activeSelWords: List<WordToken> = emptyList()
    private var activeSelRange: Pair<Int, Int>? = null

    private var annotationsByPage: Map<Int, List<AnnotationEntity>> = emptyMap()
    private var matchesByPage: Map<Int, List<Pair<RectF, Boolean>>> = emptyMap()

    fun setWordSelection(pageIndex: Int, words: List<WordToken>, startIdx: Int, endIdx: Int) {
        activeSelPage = pageIndex
        activeSelWords = words
        activeSelRange = startIdx to endIdx
        notifyDataSetChanged()
    }

    fun clearSelection() {
        activeSelPage = -1
        activeSelWords = emptyList()
        activeSelRange = null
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
            pv.commentPlacementMode = commentPlacementMode
            pv.activeHighlightColorHex = activeHighlightColorHex
            pv.onHighlightCreated = { rect -> onHighlightCreated(pageIndex, rect) }
            pv.onLongPressSelect = { nx, ny -> onLongPressSelect(pageIndex, nx, ny) }
            pv.onSelectionUpdated = { text, lines, pt -> onSelectionUpdated(pageIndex, text, lines, pt) }
            pv.onSelectionCleared = onSelectionCleared
            pv.onCommentPlaced = { nx, ny -> onCommentPlaced(pageIndex, nx, ny) }
            pv.onAnnotationTapped = onAnnotationTapped

            val pageAnns = annotationsByPage[pageIndex].orEmpty()
            val pageMatches = matchesByPage[pageIndex].orEmpty()
            val isSelPage = pageIndex == activeSelPage
            val notePoint = pendingNote?.takeIf { it.first == pageIndex }?.let { it.second to it.third }
            val estAspect = engine.getEstimatedAspect(pageIndex)

            val cached = engine.getCachedBitmap(pageIndex, targetWidth)
            pv.setPageData(
                cached, estAspect, readingMode, opacityPct, pageAnns, pageMatches,
                if (isSelPage) activeSelWords else emptyList(),
                if (isSelPage) activeSelRange else null,
                notePoint
            )

            if (cached == null) {
                renderJob = scope.launch {
                    val bmp = engine.renderPage(pageIndex, targetWidth)
                    pv.setPageData(
                        bmp, estAspect, readingMode, opacityPct, pageAnns, pageMatches,
                        if (isSelPage) activeSelWords else emptyList(),
                        if (isSelPage) activeSelRange else null,
                        notePoint
                    )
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
