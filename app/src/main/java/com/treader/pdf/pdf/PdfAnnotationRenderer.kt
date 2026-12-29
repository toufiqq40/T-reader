package com.treader.pdf.pdf

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Renders embedded annotation/form appearances (the ones Android's platform
 * [android.graphics.pdf.PdfRenderer] skips on older API levels) as a transparent
 * overlay bitmap that [PdfRenderEngine] composites over its own render.
 *
 * Cost control: the document is only loaded with PDFBox after a cheap byte scan
 * finds "/Annots" (most PDFs have none), and only pages whose annotations actually
 * carry appearance streams incur a render — results are memoised per page.
 */
class PdfAnnotationRenderer(context: Context, uri: Uri) {
    private val appContext = context.applicationContext
    private val uri = uri
    private val mutex = Mutex()
    private var document: PDDocument? = null
    private val checkedPages = ConcurrentHashMap.newKeySet<Int>()
    private val overlayPages = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var scanDone = false
    @Volatile private var scanHit = false
    @Volatile var closed = false
        private set

    /** Runs the byte scan (and document load, on a hit) off the render path. */
    suspend fun warmUp(): Boolean = withContext(Dispatchers.IO) {
        if (closed) return@withContext false
        if (!scanForAnnotations()) return@withContext false
        mutex.withLock {
            if (!closed) ensureDocument()
        }
        !closed
    }

    suspend fun renderOverlay(pageIndex: Int, widthPx: Int, heightPx: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            if (closed || widthPx <= 0 || heightPx <= 0) return@withContext null
            // warmUp() performs the potentially expensive raw scan off the page-render path.
            // Until it finishes, render the platform page immediately; ReaderActivity refreshes
            // visible pages once the scan is ready so appearances are not lost permanently.
            if (!scanDone || !scanHit) return@withContext null
            mutex.withLock {
                if (closed) return@withLock null
                try {
                    val doc = ensureDocument() ?: return@withLock null
                    if (!pageNeedsOverlay(doc, pageIndex)) return@withLock null
                    val page = doc.getPage(pageIndex)
                    val cosPage = page.cosObject
                    val savedContents = cosPage.getDictionaryObject(COSName.CONTENTS)
                    val scale = widthPx.toFloat() / page.cropBox.width.coerceAtLeast(1f)
                    val bitmap = try {
                        // Annotations only: drop the page content stream so the overlay
                        // carries nothing but appearance streams. (The Android fork's
                        // PDPage has no setContents, hence the COS-level edit.)
                        cosPage.removeItem(COSName.CONTENTS)
                        PDFRenderer(doc).renderImage(pageIndex, scale, ImageType.ARGB)
                    } finally {
                        if (savedContents != null) {
                            cosPage.setItem(COSName.CONTENTS, savedContents)
                        }
                    } ?: return@withLock null
                    if (bitmap.width <= 0 || bitmap.height <= 0 || isFullyOpaque(bitmap)) {
                        // A fully opaque overlay means the renderer filled a background;
                        // compositing it would hide the page itself. Discard.
                        bitmap.recycle()
                        return@withLock null
                    }
                    bitmap
                } catch (_: Exception) {
                    null
                }
            }
        }

    private fun pageNeedsOverlay(doc: PDDocument, pageIndex: Int): Boolean {
        if (overlayPages.contains(pageIndex)) return true
        if (checkedPages.contains(pageIndex)) return false
        val result = try {
            pageIndex in 0 until doc.numberOfPages &&
                doc.getPage(pageIndex).annotations?.any { it.normalAppearanceStream != null } == true
        } catch (_: Exception) {
            false
        }
        checkedPages.add(pageIndex)
        if (result) overlayPages.add(pageIndex)
        return result
    }

    private fun ensureDocument(): PDDocument? {
        document?.let { return it }
        return try {
            PdfTextEngine.ensurePdfBox(appContext)
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                PDDocument.load(stream, MemoryUsageSetting.setupMixed(32L * 1024 * 1024))
                    ?.also { document = it }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** One-shot scan for "/Annots" in the raw file — most PDFs never engage PDFBox at all. */
    @Synchronized
    private fun scanForAnnotations(): Boolean {
        if (scanDone) return scanHit
        val result = try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                var tail = ""
                var found = false
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val chunk = tail + String(buf, 0, read, Charsets.ISO_8859_1)
                    if (chunk.contains("/Annots")) {
                        found = true
                        break
                    }
                    tail = if (chunk.length > 16) chunk.substring(chunk.length - 16) else chunk
                }
                found
            } ?: false
        } catch (_: Exception) {
            false
        }
        scanHit = result
        scanDone = true
        return result
    }

    private fun isFullyOpaque(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        for (gy in 0..4) {
            val y = (gy * (h - 1) / 4).coerceIn(0, h - 1)
            for (gx in 0..4) {
                val x = (gx * (w - 1) / 4).coerceIn(0, w - 1)
                val alpha = (bitmap.getPixel(x, y) ushr 24) and 0xFF
                if (alpha != 0xFF) return false
            }
        }
        return true
    }

    fun close() {
        closed = true
        CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                try {
                    document?.close()
                } catch (_: Exception) {
                }
                document = null
            }
        }
    }
}
