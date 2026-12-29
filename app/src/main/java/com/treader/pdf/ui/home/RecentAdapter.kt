package com.treader.pdf.ui.home

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.data.db.PdfDocumentEntity
import com.treader.pdf.databinding.ItemRecentPdfBinding
import com.treader.pdf.pdf.PdfRenderEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecentAdapter(
    private val onClick: (PdfDocumentEntity) -> Unit,
    private val onMoreClick: (View, PdfDocumentEntity) -> Unit
) : ListAdapter<PdfDocumentEntity, RecentAdapter.Holder>(Diff) {

    private val dateFmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
    // Thumbnails used to be decodeFile()'d on the main thread inside bind(): disk I/O while
    // scrolling. They now decode on IO, downsampled, and are cancelled when the holder recycles.
    private var thumbScope: CoroutineScope? =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        if (thumbScope == null) {
            thumbScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        thumbScope?.cancel()
        thumbScope = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.cancelThumb()
        holder.boundHash = null
        super.onViewRecycled(holder)
    }

    inner class Holder(private val binding: ItemRecentPdfBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var thumbJob: Job? = null
        var boundHash: String? = null

        fun cancelThumb() {
            thumbJob?.cancel()
            thumbJob = null
        }

        fun bind(item: PdfDocumentEntity) {
            boundHash = item.fileHash
            binding.tvTitle.text = item.displayName.removeSuffix(".pdf").removeSuffix(".PDF")
                .removeSuffix(".docx").removeSuffix(".DOCX")
                .removeSuffix(".pptx").removeSuffix(".PPTX")

            val dateStr = dateFmt.format(Date(item.lastOpenedAt))
            val sizeStr = formatBytes(item.fileSize)
            val kindLabel = when (item.displayName.substringAfterLast('.', "").lowercase()) {
                "docx" -> "Word"
                "pptx" -> "PowerPoint"
                else -> "PDF"
            }
            binding.tvMeta.text = if (sizeStr.isNotEmpty()) "$kindLabel • $dateStr • $sizeStr" else "$kindLabel • $dateStr"
            binding.ivStarIndicator.visibility = if (item.isStarred) View.VISIBLE else View.GONE

            cancelThumb()
            // Clear any recycled row's image first, so a slow decode never shows the
            // previous document's cover.
            binding.ivThumb.setImageDrawable(null)
            binding.ivThumb.visibility = View.GONE
            binding.tvPdfBadge.text = when (item.displayName.substringAfterLast('.', "").lowercase()) {
                "docx" -> "DOCX"
                "pptx" -> "PPTX"
                else -> "PDF"
            }
            binding.tvPdfBadge.visibility = View.VISIBLE

            val thumbFile = PdfRenderEngine.getThumbnailFile(binding.root.context, item.fileHash)
            if (thumbFile.exists() && thumbFile.length() > 0) {
                val path = thumbFile.absolutePath
                val requestedHash = item.fileHash
                val scope = thumbScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                    .also { thumbScope = it }
                thumbJob = scope.launch {
                    val bmp = try {
                        withContext(Dispatchers.IO) {
                            ensureActive()
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(path, bounds)
                            val opts = BitmapFactory.Options()
                            var sample = 1
                            while (bounds.outWidth / (sample * 2) >= 200 && bounds.outHeight / (sample * 2) >= 260) {
                                sample *= 2
                            }
                            opts.inSampleSize = sample
                            BitmapFactory.decodeFile(path, opts)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    // Job was cancelled on rebind/recycle if the holder moved on; a corrupt
                    // file decodes to null and keeps the PDF badge instead of a stale cover.
                    if (bmp != null && boundHash == requestedHash &&
                        bindingAdapterPosition != RecyclerView.NO_POSITION
                    ) {
                        binding.ivThumb.setImageBitmap(bmp)
                        binding.ivThumb.visibility = View.VISIBLE
                        binding.tvPdfBadge.visibility = View.GONE
                    }
                }
            }

            binding.root.setOnClickListener { onClick(item) }
            binding.btnMore.setOnClickListener { onMoreClick(it, item) }
        }

        private fun formatBytes(bytes: Long): String = when {
            bytes <= 0L -> ""
            bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024f)
            else -> "%.1f MB".format(bytes / (1024f * 1024f))
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(
        ItemRecentPdfBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    object Diff : DiffUtil.ItemCallback<PdfDocumentEntity>() {
        override fun areItemsTheSame(a: PdfDocumentEntity, b: PdfDocumentEntity) = a.fileHash == b.fileHash
        override fun areContentsTheSame(a: PdfDocumentEntity, b: PdfDocumentEntity) = a == b
    }
}
