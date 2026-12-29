package com.treader.pdf.office

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.treader.pdf.pdf.PdfTextEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/** Converts DOCX/PPTX packages to cached PDFs without blocking the UI thread. */
object OfficeConverter {

    const val DOCX_MIME =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val PPTX_MIME =
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    // Bump this when the Office writer changes in a way that requires old converted PDFs to be
    // regenerated. Annotations remain keyed by the original document hash, not this cache name.
    private const val CONVERSION_VERSION = 3
    private val conversionLocks = ConcurrentHashMap<String, Mutex>()

    fun labelFor(kind: OfficeKind?): String = when (kind) {
        OfficeKind.DOCX -> "Word"
        OfficeKind.PPTX -> "PowerPoint"
        null -> "PDF"
    }

    /** Detects Office files from their display name first, then from the provider MIME type. */
    fun kindOf(context: Context, uri: Uri): OfficeKind? {
        val name = displayName(context, uri)?.lowercase().orEmpty()
        when {
            name.endsWith(".docx") -> return OfficeKind.DOCX
            name.endsWith(".pptx") -> return OfficeKind.PPTX
            name.endsWith(".pdf") -> return null
        }
        return when (runCatching { context.contentResolver.getType(uri) }.getOrNull()) {
            DOCX_MIME -> OfficeKind.DOCX
            PPTX_MIME -> OfficeKind.PPTX
            else -> null
        }
    }

    private fun displayName(context: Context, uri: Uri): String? {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment
    }

    fun convertedPdfFile(context: Context, fileHash: String): File {
        val dir = File(context.cacheDir, "converted").apply { mkdirs() }
        val safeHash = fileHash.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        return File(dir, "${safeHash.ifEmpty { "document" }}.v$CONVERSION_VERSION.pdf")
    }

    /** Checks both the header and the EOF marker; a partial temp/rename must never be accepted. */
    private fun isValidPdf(file: File): Boolean {
        if (!file.isFile || !file.canRead() || file.length() < 64L) return false
        return try {
            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(5)
                if (input.read(header) != header.size ||
                    String(header, Charsets.US_ASCII) != "%PDF-"
                ) return false
                val tailLength = minOf(input.length(), 4096L).toInt()
                input.seek(input.length() - tailLength)
                val tail = ByteArray(tailLength)
                var offset = 0
                while (offset < tail.size) {
                    val count = input.read(tail, offset, tail.size - offset)
                    if (count < 0) break
                    if (count == 0) continue
                    offset += count
                }
                String(tail, 0, offset, Charsets.ISO_8859_1).contains("%%EOF")
            }
        } catch (_: Exception) {
            false
        }
    }

    fun invalidateConvertedPdf(context: Context, fileHash: String) {
        convertedPdfFile(context, fileHash).delete()
    }

    private fun extractMedia(
        context: Context,
        uri: Uri,
        wanted: Set<String>
    ): Map<String, ByteArray> {
        if (wanted.isEmpty()) return emptyMap()
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                OfficeParsers.readZipEntries(stream, wanted)
            } ?: emptyMap()
        }.getOrDefault(emptyMap())
    }

    private fun collectDocxMedia(blocks: List<DocBlock>, out: MutableSet<String>) {
        for (block in blocks) {
            when (block) {
                is DocBlock.Image -> out.add(block.mediaPath)
                is DocBlock.Table -> block.rows.forEach { row ->
                    row.forEach { cell -> cell.images.forEach { out.add(it.mediaPath) } }
                }
                is DocBlock.Shape -> (block.fill as? PptxFill.Picture)?.let { out.add(it.mediaPath) }
                else -> Unit
            }
        }
    }

    private fun collectPptxMedia(model: PptxModel, out: MutableSet<String>) {
        for (slide in model.slides) {
            (slide.background as? PptxFill.Picture)?.let { out.add(it.mediaPath) }
            for (item in slide.items) {
                when (item) {
                    is PptxItem.Image -> out.add(item.mediaPath)
                    is PptxItem.Text -> (item.fill as? PptxFill.Picture)?.let { out.add(it.mediaPath) }
                    else -> Unit
                }
            }
        }
    }

    suspend fun ensureConvertedPdf(
        context: Context,
        uri: Uri,
        fileHash: String,
        kind: OfficeKind
    ): File? = withContext(Dispatchers.IO) {
        val target = convertedPdfFile(context, fileHash)
        val lock = conversionLocks.computeIfAbsent(fileHash) { Mutex() }
        lock.withLock {
            if (isValidPdf(target)) return@withLock target

            try {
                PdfTextEngine.ensurePdfBox(context)
                // Pass 1: XML/rels only (media entries are skipped, not retained).
                val xmlEntries = context.contentResolver.openInputStream(uri)?.use { stream ->
                    OfficeParsers.readZipXml(stream)
                } ?: return@withLock null
                ensureActive()

                val tmp = File.createTempFile("office-", ".pdf.tmp", target.parentFile)
                try {
                    PDDocument().use { document ->
                        when (kind) {
                            OfficeKind.DOCX -> {
                                val parsed = OfficeParsers.parseDocx(xmlEntries)
                                ensureActive()
                                val wanted = HashSet<String>()
                                collectDocxMedia(parsed.blocks, wanted)
                                collectDocxMedia(parsed.headerBlocks, wanted)
                                collectDocxMedia(parsed.footerBlocks, wanted)
                                val media = extractMedia(context, uri, wanted)
                                OfficePdfWriter().writeDocx(document, parsed.copy(media = media))
                            }
                            OfficeKind.PPTX -> {
                                val parsed = OfficeParsers.parsePptx(xmlEntries)
                                ensureActive()
                                val wanted = HashSet<String>()
                                collectPptxMedia(parsed, wanted)
                                val media = extractMedia(context, uri, wanted)
                                OfficePdfWriter().writePptx(document, parsed.copy(media = media))
                            }
                        }
                        ensureActive()
                        document.save(tmp)
                    }
                    if (!isValidPdf(tmp)) return@withLock null
                    if (target.exists() && !target.delete()) {
                        // Keep the old cache if it cannot be removed; copying below will still
                        // overwrite it when the platform permits that operation.
                    }
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    target.takeIf { isValidPdf(it) }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }
}
