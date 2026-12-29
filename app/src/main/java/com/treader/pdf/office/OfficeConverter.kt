package com.treader.pdf.office

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Converts DOCX/PPTX documents to cached PDFs (keyed by the original file's
 * hash, so annotations/bookmarks/recents keep working against the original
 * file while rendering/search run on the converted PDF). Conversion happens
 * once; reopening is instant.
 */
object OfficeConverter {

    const val DOCX_MIME =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val PPTX_MIME =
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    fun labelFor(kind: OfficeKind?): String = when (kind) {
        OfficeKind.DOCX -> "Word"
        OfficeKind.PPTX -> "PowerPoint"
        null -> "PDF"
    }

    /**
     * Detects DOCX/PPTX from the display name extension first (some providers
     * report octet-stream), then the MIME type. Null means a native PDF.
     */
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
        return File(dir, "$fileHash.pdf")
    }

    private fun isValidPdf(file: File): Boolean {
        if (!file.exists() || file.length() < 64) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(5)
                input.read(header) == 5 && String(header, Charsets.US_ASCII) == "%PDF-"
            }
        } catch (_: Exception) {
            false
        }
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
        if (isValidPdf(target)) return@withContext target

        try {
            runCatching { PDFBoxResourceLoader.init(context) }
            // Pass 1: XML/rels only (media entries are skipped, not retained) — fast and light.
            val xmlEntries = context.contentResolver.openInputStream(uri)?.use { stream ->
                OfficeParsers.readZipXml(stream)
            } ?: return@withContext null
            ensureActive()

            val tmp = File(target.parentFile, "$fileHash.pdf.tmp")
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
                            OfficePdfWriter.writeDocx(document, parsed.copy(media = media))
                        }
                        OfficeKind.PPTX -> {
                            val parsed = OfficeParsers.parsePptx(xmlEntries)
                            ensureActive()
                            val wanted = HashSet<String>()
                            collectPptxMedia(parsed, wanted)
                            val media = extractMedia(context, uri, wanted)
                            OfficePdfWriter.writePptx(document, parsed.copy(media = media))
                        }
                    }
                    document.save(tmp)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                tmp.delete()
                throw e
            } catch (_: Exception) {
                tmp.delete()
                return@withContext null
            } catch (_: OutOfMemoryError) {
                tmp.delete()
                return@withContext null
            }
            if (!isValidPdf(tmp)) {
                tmp.delete()
                return@withContext null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.takeIf { isValidPdf(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}
