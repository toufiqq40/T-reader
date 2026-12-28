package com.treader.pdf.ui.reader

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.treader.pdf.R
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.databinding.ItemIndexRowBinding
import com.treader.pdf.databinding.SheetIndexBinding
import com.treader.pdf.pdf.TocEntry

class IndexBottomSheet(
    private val initialTab: Int, // 0 = Bookmarks, 1 = TOC, 2 = Comments
    private val currentPageBookmarked: Boolean,
    private val toc: List<TocEntry>,
    private val bookmarks: List<BookmarkEntity>,
    private val annotations: List<AnnotationEntity>,
    private val onBackToMenu: () -> Unit,
    private val onToggleCurrentBookmark: () -> Unit,
    private val onJumpToPage: (Int) -> Unit,
    private val onDeleteBookmark: (BookmarkEntity) -> Unit,
    private val onDeleteAnnotation: (AnnotationEntity) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: SheetIndexBinding? = null
    private val binding get() = _binding!!

    override fun getTheme(): Int = R.style.TReaderBottomSheet

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetIndexBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.rvIndexItems.layoutManager = LinearLayoutManager(requireContext())
        binding.btnIndexBack.setOnClickListener {
            dismiss()
            onBackToMenu()
        }
        binding.rowAddCurrentBookmark.setOnClickListener {
            onToggleCurrentBookmark()
            dismiss()
        }
        binding.tvSheetAddBm.text = if (currentPageBookmarked) {
            "Remove bookmark from this page"
        } else {
            "Add bookmark to this page"
        }

        binding.tabBookmarks.setOnClickListener { showTab(0) }
        binding.tabToc.setOnClickListener { showTab(1) }

        showTab(initialTab)
    }

    private fun showTab(tab: Int) {
        if (tab == 2) {
            // Comment / Highlight list mode
            binding.tabBookmarks.visibility = View.GONE
            binding.tabToc.visibility = View.GONE
            binding.rowAddCurrentBookmark.visibility = View.GONE
            val rows = annotations.map { Row.Ann(it) }
            binding.tvEmptyTab.text = "No comments or highlights yet."
            binding.tvEmptyTab.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            binding.rvIndexItems.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            binding.rvIndexItems.adapter = RowAdapter(rows)
            return
        }

        val isBm = tab == 0
        binding.tvTabBookmarks.setTextColor(requireContext().getColor(if (isBm) R.color.text_primary else R.color.text_secondary))
        binding.tvTabToc.setTextColor(requireContext().getColor(if (!isBm) R.color.text_primary else R.color.text_secondary))
        binding.indBookmarks.visibility = if (isBm) View.VISIBLE else View.INVISIBLE
        binding.indToc.visibility = if (!isBm) View.VISIBLE else View.INVISIBLE
        binding.rowAddCurrentBookmark.visibility = if (isBm) View.VISIBLE else View.GONE

        val rows = if (isBm) bookmarks.map { Row.Bm(it) } else toc.map { Row.Toc(it) }
        binding.tvEmptyTab.text = if (isBm) "No bookmarks yet." else "This PDF has no embedded table of contents."
        binding.tvEmptyTab.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.rvIndexItems.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        binding.rvIndexItems.adapter = RowAdapter(rows)
    }

    private sealed class Row {
        data class Bm(val item: BookmarkEntity) : Row()
        data class Toc(val item: TocEntry) : Row()
        data class Ann(val item: AnnotationEntity) : Row()
    }

    private inner class RowAdapter(private val items: List<Row>) : RecyclerView.Adapter<RowAdapter.VH>() {
        inner class VH(val b: ItemIndexRowBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
            ItemIndexRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = holder.b
            when (val row = items[position]) {
                is Row.Bm -> {
                    b.colorStripe.visibility = View.GONE
                    b.tvRowSubtitle.visibility = View.GONE
                    b.tvRowPage.visibility = View.GONE
                    b.ivRowChevron.visibility = View.GONE
                    b.btnRowDelete.visibility = View.VISIBLE
                    b.tvRowTitle.text = row.item.label
                    b.root.setOnClickListener { onJumpToPage(row.item.pageIndex); dismiss() }
                    b.btnRowDelete.setOnClickListener { onDeleteBookmark(row.item); dismiss() }
                }
                is Row.Toc -> {
                    b.colorStripe.visibility = View.GONE
                    b.tvRowSubtitle.visibility = View.GONE
                    b.btnRowDelete.visibility = View.GONE
                    b.tvRowPage.visibility = View.GONE
                    b.ivRowChevron.visibility = if (row.item.hasChildren) View.VISIBLE else View.GONE
                    b.tvRowTitle.text = "${"    ".repeat(row.item.depth)}${row.item.title}"
                    b.root.setOnClickListener { onJumpToPage(row.item.pageIndex); dismiss() }
                }
                is Row.Ann -> {
                    b.colorStripe.visibility = View.VISIBLE
                    val col = try { Color.parseColor(row.item.colorHex) } catch (_: Exception) { Color.YELLOW }
                    b.colorStripe.setBackgroundColor(if (row.item.isStickyNote) Color.parseColor("#FFD60A") else col)
                    b.tvRowTitle.text = if (row.item.snippet.isNotBlank()) row.item.snippet
                    else if (row.item.isStickyNote) "Comment" else "Highlight"
                    b.tvRowSubtitle.visibility = if (row.item.note.isNotBlank()) View.VISIBLE else View.GONE
                    b.tvRowSubtitle.text = row.item.note
                    b.tvRowPage.visibility = View.VISIBLE
                    b.tvRowPage.text = "p. ${row.item.pageIndex + 1}"
                    b.ivRowChevron.visibility = View.GONE
                    b.btnRowDelete.visibility = View.VISIBLE
                    b.root.setOnClickListener { onJumpToPage(row.item.pageIndex); dismiss() }
                    b.btnRowDelete.setOnClickListener { onDeleteAnnotation(row.item); dismiss() }
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
