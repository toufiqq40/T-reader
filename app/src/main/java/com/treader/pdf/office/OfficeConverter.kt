package com.treader.pdf.office

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.treader.pdf.TLog
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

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

    /** Detects DOCX/PPTX from a file's extension. Null means "not an Office document". */
    fun kindOf(file: File): OfficeKind? = when (file.extension.lowercase()) {
        "docx" -> OfficeKind.DOCX
        "pptx" -> OfficeKind.PPTX
        else -> null
    }

    /**
     * Easy one-shot conversion: DOCX/PPTX at [uri] -> PDF at [output].
     * Returns the output file on success, null when the input is not a supported
     * Office document or conversion fails. Unlike [ensureConvertedPdf] this writes
     * exactly where the caller wants (no cache), so it serves "Convert to PDF" actions.
     */
    suspend fun convertToPdf(context: Context, uri: Uri, output: File): File? {
        val kind = kindOf(context, uri) ?: return null
        if (output.exists() && !isValidPdf(output)) output.delete()
        return convertToFile(context, uri, kind, output)
    }

    /** File-based variant of [convertToPdf] for documents already on local storage. */
    suspend fun convertToPdf(context: Context, input: File, output: File): File? {
        val kind = kindOf(input) ?: return null
        return withContext(Dispatchers.IO) {
            runCatching { PDFBoxResourceLoader.init(context) }
            val bytes = try {
                input.inputStream().use { stream -> readCappedBytes(stream, MAX_INPUT_BYTES) }
            } catch (e: Exception) {
                TLog.w("OfficeConverter", "input read failed", e)
                return@withContext null
            } catch (_: OutOfMemoryError) {
                return@withContext null
            }
            if (convertBytes(kind, bytes, output)) output else null
        }
    }

    /**
     * Pure-JVM core (no Android APIs): converts in-memory DOCX/PPTX bytes to a PDF
     * file. Used by the file-based converter and by unit tests.
     */
    fun convertBytes(kind: OfficeKind, input: ByteArray, output: File): Boolean {
        return try {
            output.parentFile?.mkdirs()
            // Pass 1: XML/rels only (media skipped, not retained) — fast and light.
            val xmlEntries = OfficeParsers.readZipXml(ByteArrayInputStream(input))
            PDDocument().use { document ->
                when (kind) {
                    OfficeKind.DOCX -> {
                        val parsed = OfficeParsers.parseDocx(xmlEntries)
                        val wanted = HashSet<String>()
                        collectDocxMedia(parsed.blocks, wanted)
                        collectDocxMedia(parsed.headerBlocks, wanted)
                        collectDocxMedia(parsed.footerBlocks, wanted)
                        collectDocxMedia(parsed.firstHeaderBlocks, wanted)
                        collectDocxMedia(parsed.firstFooterBlocks, wanted)
                        val media = OfficeParsers.readZipEntries(ByteArrayInputStream(input), wanted)
                        OfficePdfWriter.writeDocx(document, parsed.copy(media = media))
                    }
                    OfficeKind.PPTX -> {
                        val parsed = OfficeParsers.parsePptx(xmlEntries)
                        val wanted = HashSet<String>()
                        collectPptxMedia(parsed, wanted)
                        val media = OfficeParsers.readZipEntries(ByteArrayInputStream(input), wanted)
                        OfficePdfWriter.writePptx(document, parsed.copy(media = media))
                    }
                }
                document.save(output)
            }
            isValidPdf(output)
        } catch (e: Exception) {
            TLog.w("OfficeConverter", "conversion failed", e)
            false
        } catch (_: OutOfMemoryError) {
            false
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

    private const val MAX_INPUT_BYTES = 512L * 1024 * 1024

    /** Bounded read: an absurdly large input fails the conversion instead of OOMing. */
    private fun readCappedBytes(stream: InputStream, capBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buffer)
            if (n == -1) break
            total += n
            if (total > capBytes) throw IOException("Input exceeds size limit")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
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
        }.onFailure { e -> TLog.w("OfficeConverter", "media extraction failed", e) }
            .getOrDefault(emptyMap())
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
                    is PptxItem.Table -> for (row in item.rows) for (cell in row) {
                        (cell.fill as? PptxFill.Picture)?.let { out.add(it.mediaPath) }
                    }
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
    ): File? {
        val target = convertedPdfFile(context, fileHash)
        if (isValidPdf(target)) return target
        return convertToFile(context, uri, kind, target)
    }

    /** Streaming conversion into [target] via a validated temp file (atomic replace). */
    private suspend fun convertToFile(
        context: Context,
        uri: Uri,
        kind: OfficeKind,
        target: File
    ): File? = withContext(Dispatchers.IO) {
        if (isValidPdf(target)) return@withContext target
        target.parentFile?.mkdirs()

        try {
            runCatching { PDFBoxResourceLoader.init(context) }
            // Pass 1: XML/rels only (media entries are skipped, not retained) — fast and light.
            val xmlEntries = context.contentResolver.openInputStream(uri)?.use { stream ->
                OfficeParsers.readZipXml(stream)
            } ?: return@withContext null
            ensureActive()

            val tmp = File(target.parentFile, "${target.name}.tmp")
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
                            collectDocxMedia(parsed.firstHeaderBlocks, wanted)
                            collectDocxMedia(parsed.firstFooterBlocks, wanted)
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
            } catch (e: Exception) {
                TLog.w("OfficeConverter", "conversion failed", e)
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
        } catch (e: Exception) {
            TLog.w("OfficeConverter", "convertToFile failed", e)
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}
