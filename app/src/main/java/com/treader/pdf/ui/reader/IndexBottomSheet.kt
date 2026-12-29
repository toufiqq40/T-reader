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
import com.treader.pdf.pdf.TocNode

class IndexBottomSheet : BottomSheetDialogFragment() {

    private val host get() = requireActivity() as ReaderSheetHost

    private val tocTree get() = host.sheetToc

    companion object {
        private const val ARG_TAB = "tab"
        fun newInstance(tab: Int) = IndexBottomSheet().apply {
            arguments = Bundle().apply { putInt(ARG_TAB, tab) }
        }
    }

    private var _binding: SheetIndexBinding? = null
    private val binding get() = _binding!!
    private val rowAdapter = RowAdapter()

    override fun getTheme(): Int = R.style.TReaderBottomSheet

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetIndexBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Restored after the screen was recreated: the document is still loading, so close
        if (savedInstanceState != null) {
            dismissAllowingStateLoss()
            return
        }
        binding.rvIndexItems.layoutManager = LinearLayoutManager(requireContext())
        binding.rvIndexItems.adapter = rowAdapter

        binding.btnIndexBack.setOnClickListener {
            val h = host
            dismiss()
            h.showMenu()
        }
        binding.rowAddCurrentBookmark.setOnClickListener {
            host.toggleBookmark()
            dismiss()
        }
        binding.tvSheetAddBm.text = if (host.sheetPageBookmarked) {
            "Remove bookmark from this page"
        } else {
            "Add bookmark to this page"
        }

        binding.tabBookmarks.setOnClickListener { showTab(0) }
        binding.tabToc.setOnClickListener { showTab(1) }

        showTab(requireArguments().getInt(ARG_TAB))
    }

    private fun flattenVisibleToc(nodes: List<TocNode>, out: MutableList<TocNode>) {
        for (node in nodes) {
            out.add(node)
            if (node.isExpanded && node.children.isNotEmpty()) {
                flattenVisibleToc(node.children, out)
            }
        }
    }

    private fun refreshTocInPlace() {
        val flat = mutableListOf<TocNode>()
        flattenVisibleToc(tocTree, flat)
        rowAdapter.updateItems(flat.map { Row.Toc(it) })
    }

    private fun showTab(tab: Int) {
        binding.tabBookmarks.visibility = View.VISIBLE
        binding.tabToc.visibility = View.VISIBLE
        if (tab == 2) {
            binding.tabBookmarks.visibility = View.GONE
            binding.tabToc.visibility = View.GONE
            binding.rowAddCurrentBookmark.visibility = View.GONE
            val rows = host.sheetAnnotations.map { Row.Ann(it) }
            binding.tvEmptyTab.text = "No comments or highlights yet."
            binding.tvEmptyTab.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            binding.rvIndexItems.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            rowAdapter.updateItems(rows)
            return
        }

        val isBm = tab == 0
        binding.tvTabBookmarks.setTextColor(requireContext().getColor(if (isBm) R.color.text_primary else R.color.text_secondary))
        binding.tvTabToc.setTextColor(requireContext().getColor(if (!isBm) R.color.text_primary else R.color.text_secondary))
        binding.indBookmarks.visibility = if (isBm) View.VISIBLE else View.INVISIBLE
        binding.indToc.visibility = if (!isBm) View.VISIBLE else View.INVISIBLE
        binding.rowAddCurrentBookmark.visibility = if (isBm) View.VISIBLE else View.GONE

        if (isBm) {
            val rows = host.sheetBookmarks.map { Row.Bm(it) }
            binding.tvEmptyTab.text = "No bookmarks yet."
            binding.tvEmptyTab.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            binding.rvIndexItems.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            rowAdapter.updateItems(rows)
        } else {
            val flat = mutableListOf<TocNode>()
            flattenVisibleToc(tocTree, flat)
            binding.tvEmptyTab.text = "This PDF has no embedded table of contents."
            binding.tvEmptyTab.visibility = if (flat.isEmpty()) View.VISIBLE else View.GONE
            binding.rvIndexItems.visibility = if (flat.isEmpty()) View.GONE else View.VISIBLE
            rowAdapter.updateItems(flat.map { Row.Toc(it) })
        }
    }

    private sealed class Row {
        data class Bm(val item: BookmarkEntity) : Row()
        data class Toc(val node: TocNode) : Row()
        data class Ann(val item: AnnotationEntity) : Row()
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {
        private var items: List<Row> = emptyList()

        fun updateItems(next: List<Row>) {
            items = next
            notifyDataSetChanged()
        }

        inner class VH(val b: ItemIndexRowBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
            ItemIndexRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = holder.b
            when (val row = items[position]) {
                is Row.Bm -> {
                    b.rowContainer.setPaddingRelative(48, 28, 36, 28)
                    b.colorStripe.visibility = View.GONE
                    b.tvRowSubtitle.visibility = View.GONE
                    b.tvRowPage.visibility = View.GONE
                    b.btnRowExpand.visibility = View.GONE
                    b.btnRowDelete.visibility = View.VISIBLE
                    b.tvRowTitle.text = row.item.label
                    b.root.setOnClickListener { host.goToPage(row.item.pageIndex); dismiss() }
                    b.btnRowDelete.setOnClickListener { host.removeBookmark(row.item); dismiss() }
                }
                is Row.Toc -> {
                    val indent = 36 + (row.node.depth * 36)
                    b.rowContainer.setPaddingRelative(indent, 26, 20, 26)
                    b.colorStripe.visibility = View.GONE
                    b.tvRowSubtitle.visibility = View.GONE
                    b.btnRowDelete.visibility = View.GONE
                    b.tvRowPage.visibility = View.VISIBLE
                    b.tvRowPage.text = "p. ${row.node.pageIndex + 1}"
                    b.tvRowTitle.text = row.node.title

                    if (row.node.children.isNotEmpty()) {
                        b.btnRowExpand.visibility = View.VISIBLE
                        b.btnRowExpand.setImageResource(
                            if (row.node.isExpanded) R.drawable.ic_chevron_down
                            else R.drawable.ic_chevron_right
                        )
                        // Updates adapter in place -> preserves exact scroll position!
                        b.btnRowExpand.setOnClickListener {
                            row.node.isExpanded = !row.node.isExpanded
                            refreshTocInPlace()
                        }
                    } else {
                        b.btnRowExpand.visibility = View.GONE
                    }
                    b.root.setOnClickListener { host.goToSection(row.node.pageIndex, row.node.top); dismiss() }
                }
                is Row.Ann -> {
                    b.rowContainer.setPaddingRelative(44, 28, 24, 28)
                    b.colorStripe.visibility = View.VISIBLE
                    val col = try { Color.parseColor(row.item.colorHex) } catch (_: Exception) { Color.YELLOW }
                    b.colorStripe.setBackgroundColor(if (row.item.isStickyNote) Color.parseColor("#FFD60A") else col)
                    b.tvRowTitle.text = if (row.item.snippet.isNotBlank()) row.item.snippet
                    else if (row.item.isStickyNote) "Comment" else "Highlight"
                    b.tvRowSubtitle.visibility = if (row.item.note.isNotBlank()) View.VISIBLE else View.GONE
                    b.tvRowSubtitle.text = row.item.note
                    b.tvRowPage.visibility = View.VISIBLE
                    b.tvRowPage.text = "p. ${row.item.pageIndex + 1}"
                    b.btnRowExpand.visibility = View.GONE
                    b.btnRowDelete.visibility = View.VISIBLE
                    b.root.setOnClickListener { host.goToPage(row.item.pageIndex); dismiss() }
                    b.btnRowDelete.setOnClickListener { host.removeAnnotation(row.item); dismiss() }
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
