package com.treader.pdf.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import com.treader.pdf.TLog
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationFileAttachment
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLine
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationSquareCircle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationUnknown
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDCaretAppearanceHandler
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDFileAttachmentAppearanceHandler
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDFreeTextAppearanceHandler
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDInkAppearanceHandler
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDPolygonAppearanceHandler
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDPolylineAppearanceHandler
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.handlers.PDSoundAppearanceHandler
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
    private val appearanceDonePages = ConcurrentHashMap.newKeySet<Int>()
    private var fieldsRefreshed = false
    private val checkedPages = ConcurrentHashMap.newKeySet<Int>()
    private val overlayPages = ConcurrentHashMap.newKeySet<Int>()
    @Volatile private var scanDone = false
    @Volatile private var scanHit = false
    @Volatile var closed = false
        private set

    /** Runs the byte scan (and document load, on a hit) off the render path. */
    suspend fun warmUp(): Unit = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        if (!scanForAnnotations()) return@withContext
        mutex.withLock {
            if (!closed) ensureDocument()
        }
    }

    suspend fun renderOverlay(pageIndex: Int, widthPx: Int, heightPx: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            if (closed || widthPx <= 0 || heightPx <= 0) return@withContext null
            if (!scanForAnnotations()) return@withContext null
            mutex.withLock {
                if (closed) return@withLock null
                try {
                    val doc = ensureDocument() ?: return@withLock null
                    if (!pageNeedsOverlay(doc, pageIndex)) return@withLock null
                    // Many producers save annotations without appearance streams; synthesise
                    // them (PDFBox handlers) so the render below can draw everything.
                    generateAppearances(doc, pageIndex)
                    val page = doc.getPage(pageIndex)
                    val stamps = page.annotations.orEmpty()
                        .filterIsInstance<PDAnnotationRubberStamp>()
                        .filter { it.normalAppearanceStream == null }
                    var bitmap: Bitmap? = null
                    if (page.annotations?.any { it.normalAppearanceStream != null } == true) {
                        val cosPage = page.cosObject
                        val savedContents = cosPage.getDictionaryObject(COSName.CONTENTS)
                        val scale = widthPx.toFloat() / page.cropBox.width.coerceAtLeast(1f)
                        bitmap = try {
                            // Annotations only: drop the page content stream so the overlay
                            // carries nothing but appearance streams. (The Android fork's
                            // PDPage has no setContents, hence the COS-level edit.)
                            cosPage.removeItem(COSName.CONTENTS)
                            PDFRenderer(doc).renderImage(pageIndex, scale, ImageType.ARGB)
                        } finally {
                            if (savedContents != null) {
                                cosPage.setItem(COSName.CONTENTS, savedContents)
                            }
                        }
                        if (bitmap != null &&
                            (bitmap.width <= 0 || bitmap.height <= 0 || isFullyOpaque(bitmap))
                        ) {
                            // A fully opaque overlay means the renderer filled a background;
                            // compositing it would hide the page itself. Discard.
                            bitmap.recycle()
                            bitmap = null
                        }
                    }
                    if (stamps.isNotEmpty()) {
                        if (bitmap == null) {
                            bitmap = try {
                                Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                            } catch (_: Exception) {
                                null
                            }
                        }
                        val target = bitmap ?: return@withLock null
                        drawStamps(target, page, stamps)
                        return@withLock target
                    }
                    bitmap
                } catch (_: Exception) {
                    null
                }
            }
        }

    /** Annotation kinds PDFBox can synthesise an appearance for when none was saved. */
    private fun isGeneratable(ann: PDAnnotation): Boolean = when (ann) {
        is PDAnnotationTextMarkup, is PDAnnotationSquareCircle, is PDAnnotationLine,
        is PDAnnotationText, is PDAnnotationLink, is PDAnnotationFileAttachment -> true
        is PDAnnotationUnknown ->
            ann.cosObject.getNameAsString(COSName.SUBTYPE) in GENERATABLE_UNKNOWN
        else -> false
    }

    /** Generates appearances for form fields whose widgets never got one. Only the
     *  fields actually missing appearances are refreshed; the rest keep theirs. */
    private fun refreshFieldAppearances(doc: PDDocument) {
        if (fieldsRefreshed) return
        fieldsRefreshed = true
        try {
            val acroForm = doc.documentCatalog.acroForm ?: return
            val needed = acroForm.fields.filter { field ->
                field.widgets.any { it.normalAppearanceStream == null }
            }
            if (needed.isNotEmpty()) acroForm.refreshAppearances(needed)
        } catch (_: Exception) {
        }
    }

    /** Synthesises appearance streams for one page's annotations (once per page). */
    private fun generateAppearances(doc: PDDocument, pageIndex: Int) {
        if (!appearanceDonePages.add(pageIndex)) return
        val page = try { doc.getPage(pageIndex) } catch (_: Exception) { return }
        val anns = try { page.annotations } catch (_: Exception) { null } ?: return
        for (ann in anns) {
            try {
                if (ann.normalAppearanceStream != null) continue
                when (ann) {
                    is PDAnnotationTextMarkup -> ann.constructAppearances(doc)
                    is PDAnnotationSquareCircle -> ann.constructAppearances(doc)
                    is PDAnnotationLine -> ann.constructAppearances(doc)
                    is PDAnnotationText -> ann.constructAppearances(doc)
                    is PDAnnotationLink -> ann.constructAppearances(doc)
                    is PDAnnotationFileAttachment ->
                        PDFileAttachmentAppearanceHandler(ann, doc).generateAppearanceStreams()
                    is PDAnnotationUnknown -> when (ann.cosObject.getNameAsString(COSName.SUBTYPE)) {
                        "Ink" -> PDInkAppearanceHandler(ann, doc).generateAppearanceStreams()
                        "FreeText" -> PDFreeTextAppearanceHandler(ann, doc).generateAppearanceStreams()
                        "Caret" -> PDCaretAppearanceHandler(ann, doc).generateAppearanceStreams()
                        "Polygon" -> PDPolygonAppearanceHandler(ann, doc).generateAppearanceStreams()
                        "PolyLine" -> PDPolylineAppearanceHandler(ann, doc).generateAppearanceStreams()
                        "Sound" -> PDSoundAppearanceHandler(ann, doc).generateAppearanceStreams()
                        else -> Unit
                    }
                    else -> Unit
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Rubber stamps saved without an appearance stream: draw a labelled stamp box. */
    private fun drawStamps(bitmap: Bitmap, page: PDPage, stamps: List<PDAnnotationRubberStamp>) {
        val crop = page.cropBox
        val rotation = ((page.rotation % 360) + 360) % 360
        val canvas = Canvas(bitmap)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (bitmap.width / crop.width.coerceAtLeast(1f) * 1.5f).coerceAtLeast(1f)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        for (stamp in stamps) {
            try {
                val r = stamp.rectangle ?: continue
                val a = mapPoint(r.lowerLeftX, r.lowerLeftY, crop, rotation, bitmap.width, bitmap.height)
                val b = mapPoint(r.upperRightX, r.upperRightY, crop, rotation, bitmap.width, bitmap.height)
                val rect = RectF(
                    minOf(a.x, b.x), minOf(a.y, b.y),
                    maxOf(a.x, b.x), maxOf(a.y, b.y)
                )
                if (rect.width() <= 0f || rect.height() <= 0f) continue
                val color = cosColorInt(stamp.cosObject.getDictionaryObject(COSName.C))
                    ?: Color.rgb(176, 0, 32)
                stroke.color = color
                textPaint.color = color
                canvas.drawRoundRect(rect, rect.width() * 0.08f, rect.height() * 0.08f, stroke)
                val label = stampLabel(stamp)
                textPaint.textSize = (rect.height() * 0.32f).coerceAtLeast(6f)
                val w = textPaint.measureText(label)
                if (w > rect.width() * 0.9f && w > 0f) {
                    textPaint.textSize *= rect.width() * 0.9f / w
                }
                val fm = textPaint.fontMetrics
                canvas.drawText(
                    label, rect.centerX(),
                    rect.centerY() - (fm.ascent + fm.descent) / 2f, textPaint
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun stampLabel(stamp: PDAnnotationRubberStamp): String {
        val raw = stamp.name?.trim().orEmpty()
            .ifBlank { stamp.cosObject.getString(COSName.CONTENTS)?.trim().orEmpty() }
        if (raw.isBlank()) return "STAMP"
        // "NotForPublicRelease" -> "NOT FOR PUBLIC RELEASE"
        val spaced = StringBuilder()
        for ((i, ch) in raw.withIndex()) {
            if (ch.isUpperCase() && i > 0 && !spaced.endsWith(' ')) spaced.append(' ')
            spaced.append(ch)
        }
        return spaced.toString().uppercase().take(28)
    }

    private fun cosColorInt(base: COSBase?): Int? {
        val arr = base as? COSArray ?: return null
        val comps = ArrayList<Float>(arr.size())
        for (item in arr) {
            val n = item as? COSNumber ?: return null
            comps.add(n.floatValue())
        }
        fun channel(v: Float): Int = (v * 255f).toInt().coerceIn(0, 255)
        return when (comps.size) {
            1 -> channel(comps[0]).let { Color.rgb(it, it, it) }
            3 -> Color.rgb(channel(comps[0]), channel(comps[1]), channel(comps[2]))
            4 -> Color.rgb(
                channel((1f - comps[0]) * (1f - comps[3])),
                channel((1f - comps[1]) * (1f - comps[3])),
                channel((1f - comps[2]) * (1f - comps[3]))
            )
            else -> null
        }
    }

    /** PDF user-space point (y up from the crop-box bottom-left) to overlay bitmap pixels,
     *  mirroring the rotation mapping the text engine uses for word boxes. */
    private fun mapPoint(
        x: Float, y: Float, crop: PDRectangle, rotation: Int, bmpW: Int, bmpH: Int
    ): PointF {
        val w = crop.width.coerceAtLeast(1f)
        val h = kotlin.math.abs(crop.height).coerceAtLeast(1f)
        val a = (x - crop.lowerLeftX) / w
        val b = 1f - (y - crop.lowerLeftY) / h
        val (nx, ny) = when (rotation) {
            90 -> (1f - b) to a
            180 -> (1f - a) to (1f - b)
            270 -> b to (1f - a)
            else -> a to b
        }
        return PointF(nx * bmpW, ny * bmpH)
    }

    private fun pageNeedsOverlay(doc: PDDocument, pageIndex: Int): Boolean {
        if (overlayPages.contains(pageIndex)) return true
        if (checkedPages.contains(pageIndex)) return false
        val result = try {
            pageIndex in 0 until doc.numberOfPages &&
                doc.getPage(pageIndex).annotations?.any {
                    it.normalAppearanceStream != null || isGeneratable(it) ||
                        it is PDAnnotationRubberStamp
                } == true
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
                    ?.also {
                        document = it
                        refreshFieldAppearances(it)
                    }
            }
        } catch (e: Exception) {
            TLog.w("PdfAnnotationRenderer", "document load failed", e)
            null
        }
    }

    /** One-shot scan for "/Annots" in the raw file — most PDFs never engage PDFBox at all. */
    private fun scanForAnnotations(): Boolean {
        if (scanDone) return scanHit
        scanDone = true
        scanHit = try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                var tail = ""
                var found = false
                var compressed = false
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val chunk = tail + String(buf, 0, read, Charsets.ISO_8859_1)
                    if (chunk.contains("/Annots")) {
                        found = true
                        break
                    }
                    // "/Annots" lives inside compressed object streams in modern PDFs, so a
                    // raw miss proves nothing there; load PDFBox in the background instead.
                    // Either hit settles the scan — stop reading here instead of streaming
                    // the rest of a possibly huge file (competing with hash/render at open).
                    if (!compressed && (chunk.contains("/ObjStm") || chunk.contains("/XRefStm"))) {
                        compressed = true
                        break
                    }
                    tail = if (chunk.length > 16) chunk.substring(chunk.length - 16) else chunk
                }
                found || compressed
            } ?: false
        } catch (_: Exception) {
            false
        }
        return scanHit
    }

    private fun isFullyOpaque(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        val ix = (w * 0.02f).toInt().coerceIn(0, w - 1)
        val iy = (h * 0.02f).toInt().coerceIn(0, h - 1)
        fun opaque(x: Int, y: Int): Boolean =
            ((bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1)) ushr 24) and 0xFF) == 0xFF
        // Corners + edge midpoints only: a filled page background is opaque there,
        // while a legitimate overlay (even a page-covering highlight) rarely covers
        // all four corners — sampling the interior would discard valid overlays.
        return opaque(ix, iy) && opaque(w - 1 - ix, iy) &&
            opaque(ix, h - 1 - iy) && opaque(w - 1 - ix, h - 1 - iy) &&
            opaque(w / 2, iy) && opaque(w / 2, h - 1 - iy) &&
            opaque(ix, h / 2) && opaque(w - 1 - ix, h / 2)
    }

    private companion object {
        /** Subtypes PDFBox 2.0.27 has no dedicated class for but can still draw. */
        val GENERATABLE_UNKNOWN = setOf("Ink", "FreeText", "Caret", "Polygon", "PolyLine", "Sound")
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
