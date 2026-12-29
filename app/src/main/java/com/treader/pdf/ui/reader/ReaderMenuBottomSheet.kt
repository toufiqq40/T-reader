package com.treader.pdf.ui.reader

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.treader.pdf.R
import com.treader.pdf.databinding.SheetReaderMenuBinding
import com.treader.pdf.ui.animation.applyPressSpring

class ReaderMenuBottomSheet : BottomSheetDialogFragment() {

    private val host get() = requireActivity() as ReaderSheetHost
    private var _binding: SheetReaderMenuBinding? = null
    private val binding get() = _binding!!
    private var starred = false

    override fun getTheme(): Int = R.style.TReaderBottomSheet

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetReaderMenuBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Restored after the screen was recreated: the document is still loading, so close
        if (savedInstanceState != null) {
            dismissAllowingStateLoss()
            return
        }
        starred = host.sheetStarred
        binding.tvMenuTitle.text = host.sheetTitle
        binding.tvMenuMeta.text = host.sheetMeta
        updateStarIcon()

        // Tactile press physics on every row.
        listOf(
            binding.btnMenuStar, binding.rowViewSettings, binding.rowPages,
            binding.rowBookmarksToc, binding.rowCommentList, binding.rowAddBookmark,
            binding.rowResetZoom
        ).forEach { it.applyPressSpring(0.97f) }

        binding.btnMenuStar.setOnClickListener {
            starred = !starred
            updateStarIcon()
            host.toggleStar()
        }

        binding.tvAddBookmarkLabel.text = if (host.sheetPageBookmarked) "Remove bookmark" else "Add bookmark"

        binding.rowViewSettings.setOnClickListener { val h = host; dismiss(); h.showViewSettings() }
        binding.rowPages.setOnClickListener { val h = host; dismiss(); h.showPagePicker() }
        binding.rowBookmarksToc.setOnClickListener { val h = host; dismiss(); h.showIndex(0) }
        binding.rowCommentList.setOnClickListener { val h = host; dismiss(); h.showIndex(2) }
        binding.rowAddBookmark.setOnClickListener { val h = host; dismiss(); h.toggleBookmark() }
        binding.tvResetZoomValue.text = "${host.sheetZoomPercent}%"
        binding.rowResetZoom.setOnClickListener { val h = host; dismiss(); h.resetZoom() }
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
