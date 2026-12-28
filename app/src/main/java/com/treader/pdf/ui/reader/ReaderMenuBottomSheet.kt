package com.treader.pdf.ui.reader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.treader.pdf.R
import com.treader.pdf.databinding.SheetReaderMenuBinding

class ReaderMenuBottomSheet(
    private val docTitle: String,
    private val docMeta: String,
    private val isStarred: Boolean,
    private val isCurrentPageBookmarked: Boolean,
    private val onToggleStar: () -> Unit,
    private val onViewSettings: () -> Unit,
    private val onPages: () -> Unit,
    private val onBookmarksAndToc: () -> Unit,
    private val onCommentList: () -> Unit,
    private val onToggleBookmark: () -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: SheetReaderMenuBinding? = null
    private val binding get() = _binding!!
    private var starred = isStarred

    override fun getTheme(): Int = R.style.TReaderBottomSheet

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetReaderMenuBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.tvMenuTitle.text = docTitle
        binding.tvMenuMeta.text = docMeta
        updateStarIcon()

        binding.btnMenuStar.setOnClickListener {
            starred = !starred
            updateStarIcon()
            onToggleStar()
        }

        binding.tvAddBookmarkLabel.text = if (isCurrentPageBookmarked) "Remove bookmark" else "Add bookmark"

        binding.rowViewSettings.setOnClickListener { dismiss(); onViewSettings() }
        binding.rowPages.setOnClickListener { dismiss(); onPages() }
        binding.rowBookmarksToc.setOnClickListener { dismiss(); onBookmarksAndToc() }
        binding.rowCommentList.setOnClickListener { dismiss(); onCommentList() }
        binding.rowAddBookmark.setOnClickListener { dismiss(); onToggleBookmark() }
    }

    private fun updateStarIcon() {
        binding.btnMenuStar.setImageResource(
            if (starred) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )
        binding.btnMenuStar.setColorFilter(
            requireContext().getColor(if (starred) R.color.accent_blue else R.color.text_primary)
        )
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
