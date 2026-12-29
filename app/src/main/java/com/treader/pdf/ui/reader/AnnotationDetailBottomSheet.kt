package com.treader.pdf.ui.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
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
    private val highlightPalette = listOf("#FFEA00", "#00E676", "#FF4081", "#00B0FF")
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

        binding.btnPrevAnn.setOnClickListener { step(-1) }
        binding.btnNextAnn.setOnClickListener { step(1) }

        binding.viewAnnColorDot.setOnClickListener {
            val ann = currentAnnotation() ?: return@setOnClickListener
            if (ann.isStickyNote) return@setOnClickListener
            val idx = highlightPalette.indexOfFirst { it.equals(ann.colorHex, ignoreCase = true) }
            val nextHex = highlightPalette[(idx + 1) % highlightPalette.size]
            host.changeColor(ann, nextHex)
            updateColorDot(nextHex)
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
                        val list = orderedAnnotations()
                        val idx = list.indexOfFirst { it.id == ann.id }
                        host.removeAnnotation(ann)
                        val remaining = list.filter { it.id != ann.id }
                        if (remaining.isEmpty()) {
                            dismiss()
                        } else {
                            val next = remaining[idx.coerceIn(0, remaining.lastIndex)]
                            currentId = next.id
                            host.selectAnnotation(next)
                            renderCurrent(next, remaining)
                        }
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

    private fun currentAnnotation(): AnnotationEntity? {
        val list = orderedAnnotations()
        return list.firstOrNull { it.id == currentId }
    }

    private fun step(delta: Int) {
        val list = orderedAnnotations()
        if (list.isEmpty()) {
            dismiss()
            return
        }
        val curIdx = list.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta + list.size) % list.size
        val next = list[nextIdx]
        currentId = next.id
        host.selectAnnotation(next)
        renderCurrent(next, list)
    }

    private fun updateColorDot(hex: String) {
        val color = try { Color.parseColor(hex) } catch (_: Exception) { Color.YELLOW }
        binding.viewAnnColorDot.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun renderCurrent(ann: AnnotationEntity, listOverride: List<AnnotationEntity>? = null) {
        val list = listOverride ?: orderedAnnotations()
        val idx = list.indexOfFirst { it.id == ann.id }.coerceAtLeast(0)
        binding.tvAnnCounter.text = "${idx + 1} of ${list.size.coerceAtLeast(1)}"
        val canStep = list.size > 1
        binding.btnPrevAnn.alpha = if (canStep) 1f else 0.3f
        binding.btnNextAnn.alpha = if (canStep) 1f else 0.3f
        binding.btnPrevAnn.isEnabled = canStep
        binding.btnNextAnn.isEnabled = canStep

        val dateStr = dateFmt.format(Date(ann.createdAt))
        binding.tvAnnDateMeta.text = "$dateStr • Page ${ann.pageIndex + 1}"

        if (ann.isStickyNote) {
            binding.tvAnnAuthor.text = "Comment"
            binding.tvAvatarInitial.text = "C"
            binding.viewAnnColorDot.visibility = View.GONE
            binding.tvAnnBody.setTypeface(null, Typeface.NORMAL)
            binding.tvAnnBody.text = ann.note.ifBlank { "No comment text" }
            binding.etAnnNoteInput.setText(ann.note)
            binding.etAnnNoteInput.hint = "Edit comment…"
        } else {
            binding.tvAnnAuthor.text = "Highlight"
            binding.tvAvatarInitial.text = "H"
            binding.viewAnnColorDot.visibility = View.VISIBLE
            updateColorDot(ann.colorHex)
            if (ann.note.isNotBlank()) {
                binding.tvAnnBody.setTypeface(null, Typeface.NORMAL)
                binding.tvAnnBody.text = ann.note
            } else if (ann.snippet.isNotBlank()) {
                binding.tvAnnBody.setTypeface(null, Typeface.ITALIC)
                binding.tvAnnBody.text = ann.snippet
            } else {
                binding.tvAnnBody.setTypeface(null, Typeface.ITALIC)
                binding.tvAnnBody.text = "Highlighted text"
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
