package com.treader.pdf.ui.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.databinding.SheetAnnotationDetailBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Panel shown when a highlight or sticky note is tapped (Acrobat-style): colour
 * swatches to recolour the whole highlight, the note text if there is one (never
 * the highlighted snippet itself), and the note editor. No per-line paging: lines
 * selected together are one highlight.
 */
class AnnotationDetailBottomSheet : BottomSheetDialogFragment() {

    private val host get() = requireActivity() as ReaderSheetHost

    companion object {
        private const val ARG_ID = "id"
        fun newInstance(id: Long) = AnnotationDetailBottomSheet().apply {
            arguments = Bundle().apply { putLong(ARG_ID, id) }
        }
    }

    private fun orderedAnnotations(): List<AnnotationEntity> = host.sheetAnnotations
    private var _binding: SheetAnnotationDetailBinding? = null
    private val binding get() = _binding!!

    private var currentId: Long = -1L
    private val dateFmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetAnnotationDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Restored after the screen was recreated: the document is still loading, so close
        if (savedInstanceState != null) {
            dismissAllowingStateLoss()
            return
        }
        currentId = requireArguments().getLong(ARG_ID)

        // Colour swatches: tap to recolour the whole highlight group
        for ((dot, hex) in swatches()) {
            dot.setOnClickListener {
                val ann = currentAnnotation() ?: return@setOnClickListener
                if (ann.isStickyNote) return@setOnClickListener
                host.changeColor(ann, hex)
                markSwatch(hex)
            }
        }

        binding.btnAnnSaveNote.setOnClickListener {
            val ann = currentAnnotation() ?: return@setOnClickListener
            val text = binding.etAnnNoteInput.text.toString().trim()
            host.saveNote(ann, text)
            renderCurrent(ann.copy(note = text))
            Toast.makeText(requireContext(), "Saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnAnnMore.setOnClickListener { anchor ->
            val ann = currentAnnotation() ?: return@setOnClickListener
            val menu = PopupMenu(requireContext(), anchor)
            if (ann.snippet.isNotBlank() || ann.note.isNotBlank()) {
                menu.menu.add(0, 1, 0, "Copy text")
            }
            menu.menu.add(0, 2, 1, "Go to page ${ann.pageIndex + 1}")
            menu.menu.add(0, 3, 2, "Delete")
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        val copyStr = if (ann.note.isNotBlank()) ann.note else ann.snippet
                        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("PDF Annotation", copyStr))
                        Toast.makeText(requireContext(), "Copied", Toast.LENGTH_SHORT).show()
                    }
                    2 -> host.selectAnnotation(ann)
                    3 -> {
                        host.removeAnnotation(ann)
                        dismiss()
                    }
                }
                true
            }
            menu.show()
        }

        val initial = currentAnnotation()
        if (initial != null) {
            host.selectAnnotation(initial)
            renderCurrent(initial)
        } else {
            dismiss()
        }
    }

    private fun swatches(): List<Pair<View, String>> = listOf(
        binding.dotAnnYellow to "#FFEA00",
        binding.dotAnnGreen to "#00E676",
        binding.dotAnnPink to "#FF4081",
        binding.dotAnnBlue to "#00B0FF"
    )

    private fun markSwatch(hex: String) {
        for ((dot, swHex) in swatches()) {
            val selected = swHex.equals(hex, ignoreCase = true)
            dot.scaleX = if (selected) 1.3f else 1f
            dot.scaleY = if (selected) 1.3f else 1f
        }
    }

    private fun currentAnnotation(): AnnotationEntity? =
        orderedAnnotations().firstOrNull { it.id == currentId }

    private fun renderCurrent(ann: AnnotationEntity) {
        val dateStr = dateFmt.format(Date(ann.createdAt))
        binding.tvAnnDateMeta.text = "$dateStr • Page ${ann.pageIndex + 1}"

        if (ann.isStickyNote) {
            binding.tvAnnAuthor.text = "Comment"
            binding.tvAvatarInitial.text = "C"
            binding.annColorRow.visibility = View.GONE
            binding.tvAnnBody.visibility = View.VISIBLE
            binding.tvAnnBody.text = ann.note.ifBlank { "No comment text" }
            binding.etAnnNoteInput.setText(ann.note)
            binding.etAnnNoteInput.hint = "Edit comment…"
        } else {
            binding.tvAnnAuthor.text = "Highlight"
            binding.tvAvatarInitial.text = "H"
            binding.annColorRow.visibility = View.VISIBLE
            markSwatch(ann.colorHex)
            // Acrobat shows only the user's note here, never the highlighted text itself
            if (ann.note.isNotBlank()) {
                binding.tvAnnBody.visibility = View.VISIBLE
                binding.tvAnnBody.text = ann.note
            } else {
                binding.tvAnnBody.visibility = View.GONE
            }
            binding.etAnnNoteInput.setText(ann.note)
            binding.etAnnNoteInput.hint = "Add a note…"
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
        (activity as? ReaderSheetHost)?.annotationSheetClosed()
    }
}
