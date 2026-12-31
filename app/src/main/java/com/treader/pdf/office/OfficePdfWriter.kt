package com.treader.pdf.office

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.ByteArrayOutputStream
import kotlin.math.cos
import kotlin.math.sin

/**
 * Typesets the parsed Office models into a real PDF with PDFBox. The output is
 * genuine text (standard 14 fonts), so the reader's native rendering, search,
 * word selection, highlights and annotations all work on converted documents
 * with no special-casing downstream. Coordinates inside this file are mostly
 * "from top of page" (matching Word/PowerPoint); conversion to PDF's
 * bottom-left origin happens at draw time.
 */
object OfficePdfWriter {

    private const val LEADING = 1.18f
    private val BLACK = floatArrayOf(0f, 0f, 0f)
    private val WHITE = floatArrayOf(1f, 1f, 1f)
    private val TOKEN_REGEX = Regex("\\n| +|\\S+")

    fun writeDocx(document: PDDocument, model: DocxModel) {
        DocxLayout(document, model).write()
    }

    fun writePptx(document: PDDocument, model: PptxModel) {
        val slidePages = ArrayList<PDPage>()
        val imageCache = HashMap<String, PDImageXObject>()
        val outlineEntries = ArrayList<OutlineEntry>()
        val pendingSlideLinks = ArrayList<Pair<PDPage, PptxLink>>()
        fun emitSlideLink(page: PDPage, link: PptxLink) {
            // Internal slide jumps ("#slide:<index>") resolve only once every page exists.
            if (link.url.startsWith("#slide:")) pendingSlideLinks.add(page to link)
            else addLinkAnnotation(page, model.pageHeightPt, link)
        }
        model.slides.forEachIndexed { index, slide ->
            val slideNumber = index + 1
            val bgRgb = when (val bg = slide.background) {
                is PptxFill.Solid -> hexRgb(bg.hex)
                is PptxFill.Gradient -> colorAtStops(bg.stops, 0.5f)
                is PptxFill.Pattern -> hexRgb(bg.bgHex)
                else -> null
            }
            val defaultColor =
                if (bgRgb != null && luminance(bgRgb) < 0.4f) WHITE else BLACK
            val page = PDPage(PDRectangle(model.pageWidthPt, model.pageHeightPt))
            document.addPage(page)
            slidePages.add(page)
            val cs = PDPageContentStream(document, page)
            try {
                drawSlideBackground(cs, document, model, slide, imageCache)
                val runLinks = drawSlideItems(
                    cs, document, model, slide, imageCache, defaultColor, slideNumber
                )
                for (link in slide.links) emitSlideLink(page, link)
                for (link in runLinks) emitSlideLink(page, link)
                drawSlideComments(cs, model, slide)
                val title = slide.title
                if (!title.isNullOrBlank()) {
                    outlineEntries.add(
                        OutlineEntry(1, title.take(80), index, model.pageHeightPt)
                    )
                }
            } finally {
                cs.close()
            }
            // Speaker-notes pages (with a slide thumbnail) follow their slide.
            drawNotesPages(document, model, slide, imageCache, defaultColor, slideNumber)
        }
        if (slidePages.isEmpty()) {
            document.addPage(PDPage(PDRectangle(model.pageWidthPt, model.pageHeightPt)))
        }
        for ((page, link) in pendingSlideLinks) {
            val idx = link.url.removePrefix("#slide:").toIntOrNull() ?: continue
            val destPage = slidePages.getOrNull(idx) ?: continue
            runCatching {
                val annot = PDAnnotationLink()
                annot.rectangle = PDRectangle(
                    link.xPt,
                    model.pageHeightPt - (link.yPt + link.hPt),
                    link.wPt.coerceAtLeast(1f),
                    link.hPt.coerceAtLeast(1f)
                )
                val dest = PDPageXYZDestination()
                dest.page = destPage
                dest.left = 0
                dest.top = model.pageHeightPt.toInt()
                dest.zoom = -1f
                val action = PDActionGoTo()
                action.destination = dest
                annot.action = action
                page.annotations.add(annot)
            }
        }
        if (outlineEntries.isNotEmpty() && slidePages.isNotEmpty()) {
            try {
                val outline = PDDocumentOutline()
                for (entry in outlineEntries) {
                    val page = slidePages.getOrNull(entry.page) ?: continue
                    val item = PDOutlineItem()
                    item.title = entry.title.ifBlank { "Slide" }
                    val dest = PDPageXYZDestination()
                    dest.page = page
                    dest.left = 0
                    dest.top = entry.yBottom.toInt()
                    dest.zoom = -1f
                    item.destination = dest
                    runCatching { item.openNode() }
                    outline.addLast(item)
                }
                document.documentCatalog.documentOutline = outline
            } catch (_: Exception) {
                // Bookmarks are a nicety; never fail conversion over them.
            }
        }
    }

    /** Draws every item of a slide; returns link rectangles from text runs. */
    private fun drawSlideItems(
        cs: PDPageContentStream,
        document: PDDocument,
        model: PptxModel,
        slide: PptxSlide,
        imageCache: MutableMap<String, PDImageXObject>,
        defaultColor: FloatArray,
        slideNumber: Int
    ): List<PptxLink> {
        val runLinks = ArrayList<PptxLink>()
        for (item in slide.items) {
            when (item) {
                is PptxItem.Text -> runLinks.addAll(
                    drawPptxTextBox(cs, document, model, imageCache, item, defaultColor, slideNumber)
                )
                is PptxItem.Image -> {
                    val bytes = model.media[item.mediaPath] ?: continue
                    drawImagePlaced(
                        cs, document, bytes, item.mediaPath, imageCache,
                        item.xPt, item.yPt, item.wPt, item.hPt, model.pageHeightPt,
                        item.rotationDeg, item.flipH, item.flipV,
                        item.cropL, item.cropT, item.cropR, item.cropB
                    )
                }
                is PptxItem.Table -> drawPptxTable(cs, document, model, item, imageCache, defaultColor, runLinks)
                is PptxItem.Chart -> drawChart(
                    cs, item.chart, item.xPt, item.yPt, item.wPt, item.hPt,
                    model.pageHeightPt, defaultColor
                )
                is PptxItem.Diagram -> drawDiagram(
                    cs, item.xPt, item.yPt, item.wPt, item.hPt,
                    model.pageHeightPt, item.items
                )
                is PptxItem.Placeholder -> drawPlaceholderBox(
                    cs, item.xPt, item.yPt, item.wPt, item.hPt,
                    model.pageHeightPt, item.label
                )
            }
        }
        return runLinks
    }

    private fun addLinkAnnotation(page: PDPage, pageHeight: Float, link: PptxLink) {
        runCatching {
            val annot = PDAnnotationLink()
            annot.rectangle = PDRectangle(
                link.xPt,
                pageHeight - (link.yPt + link.hPt),
                link.wPt.coerceAtLeast(1f),
                link.hPt.coerceAtLeast(1f)
            )
            val action = PDActionURI()
            action.uri = link.url
            annot.action = action
            page.annotations.add(annot)
        }
    }

    /** Comment markers at their slide positions, plus a numbered legend along the slide foot. */
    private fun drawSlideComments(cs: PDPageContentStream, model: PptxModel, slide: PptxSlide) {
        if (slide.comments.isEmpty()) return
        val pageW = model.pageWidthPt
        val pageH = model.pageHeightPt
        val gray = floatArrayOf(0.35f, 0.35f, 0.35f)
        slide.comments.forEachIndexed { idx, comment ->
            if (comment.xPt > 0f && comment.yPt > 0f &&
                comment.xPt <= pageW && comment.yPt <= pageH
            ) {
                drawCircleFill(
                    cs, comment.xPt, pageH - comment.yPt, 7f,
                    floatArrayOf(1f, 0.92f, 0.45f)
                )
                drawTextAt(
                    cs, (idx + 1).toString(), comment.xPt - 7f, pageH - comment.yPt - 3f,
                    8f, true, BLACK, align = 1, width = 14f
                )
            }
        }
        val availW = (pageW - 36f).coerceAtLeast(50f)
        val lines = slide.comments.flatMapIndexed { idx, comment ->
            val who = if (comment.author.isBlank()) "" else " \u2014 ${comment.author}"
            val para = DocParagraph(
                runs = listOf(
                    StyleRun("${idx + 1}. ${comment.text}$who", italic = true, sizePt = 9f)
                )
            )
            buildLines(para, availW, 9f, false)
        }
        var yTop = (pageH - 48f - lines.sumOf { it.height.toDouble() }.toFloat())
            .coerceAtLeast(pageH * 0.55f)
        for (line in lines) {
            renderLine(
                cs, line,
                leftX = 18f,
                availWidth = availW,
                baselineFromBottom = pageH - (yTop + line.maxSize * 0.8f),
                align = 0,
                defaultColor = gray
            )
            yTop += line.height
        }
    }

    /**
     * Speaker-notes pages after their slide: a scaled slide thumbnail on top (like
     * PowerPoint's notes page), then the notes text flowed over as many pages as needed.
     */
    private fun drawNotesPages(
        document: PDDocument,
        model: PptxModel,
        slide: PptxSlide,
        imageCache: MutableMap<String, PDImageXObject>,
        defaultColor: FloatArray,
        slideNumber: Int
    ) {
        if (slide.notes.isEmpty()) return
        val pageW = model.pageWidthPt
        val pageH = model.pageHeightPt
        var openCs: PDPageContentStream? = null
        try {
            var page = PDPage(PDRectangle(pageW, pageH))
            document.addPage(page)
            var stream = PDPageContentStream(document, page)
            openCs = stream
            stream.setNonStrokingColor(1f, 1f, 1f)
            stream.addRect(0f, 0f, pageW, pageH)
            stream.fill()
            val thumbW = (pageW - 72f).coerceAtLeast(50f)
            val thumbH = pageH * 0.44f
            val scale = minOf(
                thumbW / model.pageWidthPt.coerceAtLeast(1f),
                thumbH / model.pageHeightPt.coerceAtLeast(1f)
            )
            val scaledW = model.pageWidthPt * scale
            val scaledH = model.pageHeightPt * scale
            val tx = (pageW - scaledW) / 2f
            val topY = 36f
            val bottomY = pageH - (topY + scaledH)
            // The thumbnail is drawn in slide coordinates under a scaling transform.
            stream.saveGraphicsState()
            stream.transform(Matrix(scale, 0f, 0f, scale, tx, bottomY))
            drawSlideBackground(stream, document, model, slide, imageCache)
            drawSlideItems(stream, document, model, slide, imageCache, defaultColor, slideNumber)
            stream.restoreGraphicsState()
            stream.setStrokingColor(0.6f, 0.6f, 0.6f)
            stream.setLineWidth(0.7f)
            stream.addRect(tx, bottomY, scaledW, scaledH)
            stream.closePath()
            stream.stroke()

            var yTop = topY + scaledH + 18f
            drawTextAt(stream, "Notes", 36f, pageH - (yTop + 10f), 13f, true, BLACK)
            yTop += 22f
            val availW = (pageW - 72f).coerceAtLeast(50f)
            for (para in slide.notes) {
                val lines = buildLines(para, availW, 12f, false)
                val paraH = lines.sumOf { it.height.toDouble() }.toFloat() +
                    para.spaceBeforePt + para.spaceAfterPt
                if (yTop + paraH > pageH - 36f) {
                    stream.close()
                    page = PDPage(PDRectangle(pageW, pageH))
                    document.addPage(page)
                    stream = PDPageContentStream(document, page)
                    openCs = stream
                    stream.setNonStrokingColor(1f, 1f, 1f)
                    stream.addRect(0f, 0f, pageW, pageH)
                    stream.fill()
                    yTop = 36f
                }
                yTop += para.spaceBeforePt
                for (line in lines) {
                    renderLine(
                        stream, line,
                        leftX = 36f,
                        availWidth = availW,
                        baselineFromBottom = pageH - (yTop + line.maxSize * 0.8f),
                        align = para.align,
                        defaultColor = BLACK
                    )
                    yTop += line.height
                }
                yTop += para.spaceAfterPt
            }
        } finally {
            openCs?.close()
        }
    }

    // ------------------------------------------------------------------ shared types

    private data class Tok(
        val text: String,
        val run: StyleRun,
        val size: Float,
        val bold: Boolean,
        val newline: Boolean = false,
        val family: String? = null
    ) {
        val space: Boolean get() = !newline && text.isNotEmpty() && text.isBlank()
    }

    private class Line(
        val toks: List<Tok>,
        val widths: List<Float>,
        val width: Float,
        val height: Float,
        val maxSize: Float,
        val lastInPara: Boolean
    )

    private data class OutlineEntry(val level: Int, val title: String, val page: Int, val yBottom: Float)

    // ------------------------------------------------------------------ fonts / measuring

    /** Shared standard-14 font picker (also used by [MetafileRenderer]). */
    internal fun fontFor(bold: Boolean, italic: Boolean, family: String? = null): PDType1Font =
        when (family) {
            "serif" -> when {
                bold && italic -> PDType1Font.TIMES_BOLD_ITALIC
                bold -> PDType1Font.TIMES_BOLD
                italic -> PDType1Font.TIMES_ITALIC
                else -> PDType1Font.TIMES_ROMAN
            }
            "mono" -> when {
                bold && italic -> PDType1Font.COURIER_BOLD_OBLIQUE
                bold -> PDType1Font.COURIER_BOLD
                italic -> PDType1Font.COURIER_OBLIQUE
                else -> PDType1Font.COURIER
            }
            else -> when {
                bold && italic -> PDType1Font.HELVETICA_BOLD_OBLIQUE
                bold -> PDType1Font.HELVETICA_BOLD
                italic -> PDType1Font.HELVETICA_OBLIQUE
                else -> PDType1Font.HELVETICA
            }
        }

    private fun measureText(text: String, font: PDType1Font, size: Float): Float =
        try {
            font.getStringWidth(text) / 1000f * size
        } catch (_: Exception) {
            text.length * size * 0.5f
        }

    private fun tokWidth(tok: Tok): Float =
        if (tok.newline || tok.text.isEmpty()) 0f
        else measureText(tok.text, fontFor(tok.bold, tok.run.italic, tok.family), tok.size) +
            tok.run.charSpacingPt * tok.text.length

    private fun hexRgb(hex: String?): FloatArray? {
        if (hex == null || hex.length != 6) return null
        val v = hex.toIntOrNull(16) ?: return null
        return floatArrayOf(
            ((v shr 16) and 0xFF) / 255f,
            ((v shr 8) and 0xFF) / 255f,
            (v and 0xFF) / 255f
        )
    }

    private fun luminance(rgb: FloatArray): Float =
        0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]

    /** Word/PowerPoint list labels: 1. / a) / IV. etc. */
    private fun formatListNumber(n: Int, format: String?, suffix: String): String {
        val body = when (format) {
            "lowerLetter" -> alphaLabel(n, false)
            "upperLetter" -> alphaLabel(n, true)
            "lowerRoman" -> romanLabel(n).lowercase()
            "upperRoman" -> romanLabel(n)
            else -> n.toString()
        }
        return body + suffix
    }

    private fun alphaLabel(n0: Int, upper: Boolean): String {
        var n = n0.coerceAtLeast(1)
        val sb = StringBuilder()
        while (n > 0) {
            n--
            sb.append((if (upper) 'A' else 'a') + n % 26)
            n /= 26
        }
        return sb.reverse().toString()
    }

    private fun romanLabel(n0: Int): String {
        var n = n0.coerceIn(1, 3999)
        val table = listOf(
            1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC",
            50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I"
        )
        val sb = StringBuilder()
        for ((v, sym) in table) {
            while (n >= v) {
                sb.append(sym)
                n -= v
            }
        }
        return sb.toString()
    }

    private fun resolveColor(run: StyleRun, defaultColor: FloatArray): FloatArray =
        run.colorHex?.let(::hexRgb) ?: defaultColor

    // ------------------------------------------------------------------ tokenizing / wrapping

    private fun tokenize(
        para: DocParagraph,
        defaultSize: Float,
        defaultBold: Boolean,
        scale: Float
    ): List<Tok> {
        val out = ArrayList<Tok>()
        for (run in para.runs) {
            val clean = sanitizeForStandardFont(run.text.replace("\t", "    "))
            if (clean.isEmpty()) continue
            val size = ((if (run.sizePt > 0f) run.sizePt else defaultSize) * scale).coerceAtLeast(1f)
            val bold = run.bold || defaultBold
            for (match in TOKEN_REGEX.findAll(clean)) {
                val v = match.value
                when {
                    v == "\n" -> out.add(Tok("", run, size, bold, newline = true, family = run.fontFamily))
                    v.isBlank() -> out.add(Tok(v, run, size, bold, family = run.fontFamily))
                    else -> out.add(Tok(v, run, size, bold, family = run.fontFamily))
                }
            }
        }
        return out
    }

    private fun splitLongWord(tok: Tok, availWidth: Float): List<Tok> {
        val chunks = ArrayList<Tok>()
        var remaining = tok.text
        // Binary-search the widest fitting prefix (text width grows monotonically
        // with length): the old one-char-at-a-time scan re-measured (and re-copied)
        // the whole remaining token per character — O(n^2) on pathological
        // whitespace-free tokens like base64 blobs or long URLs.
        while (remaining.length > 1 && tokWidth(tok.copy(text = remaining)) > availWidth) {
            var lo = 1
            var hi = remaining.length
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (tokWidth(tok.copy(text = remaining.substring(0, mid))) <= availWidth) {
                    lo = mid
                } else {
                    hi = mid - 1
                }
            }
            chunks.add(tok.copy(text = remaining.substring(0, lo)))
            remaining = remaining.substring(lo)
        }
        if (remaining.isNotEmpty()) chunks.add(tok.copy(text = remaining))
        if (chunks.isEmpty()) chunks.add(tok)
        return chunks
    }

    private fun buildLines(
        para: DocParagraph,
        availWidth: Float,
        defaultSize: Float,
        defaultBold: Boolean,
        scale: Float = 1f
    ): List<Line> {
        val avail = availWidth.coerceAtLeast(1f)
        val toks = tokenize(para, defaultSize, defaultBold, scale)
        val raw = ArrayList<List<Tok>>()
        var current = ArrayList<Tok>()
        var curWidth = 0f

        fun flush(force: Boolean = false) {
            if (current.isNotEmpty() || force) {
                raw.add(current)
                current = ArrayList()
                curWidth = 0f
            }
        }

        for (tok in toks) {
            val w = tokWidth(tok)
            when {
                tok.newline -> flush(force = true)
                tok.space -> {
                    if (current.isNotEmpty()) {
                        if (curWidth + w > avail) flush() else {
                            current.add(tok); curWidth += w
                        }
                    }
                }
                else -> {
                    if (curWidth + w <= avail) {
                        current.add(tok); curWidth += w
                    } else {
                        flush()
                        if (w <= avail) {
                            current.add(tok); curWidth += w
                        } else {
                            val chunks = splitLongWord(tok, avail)
                            for (chunk in chunks.dropLast(1)) raw.add(listOf(chunk))
                            val last = chunks.last()
                            current.add(last)
                            curWidth = tokWidth(last)
                        }
                    }
                }
            }
        }
        flush()
        if (raw.isEmpty()) raw.add(emptyList())

        val leadingFactor = if (para.lineSpacing > 0f) para.lineSpacing else 1f
        return raw.mapIndexed { index, lineToks ->
            val widths = lineToks.map(::tokWidth)
            var width = 0f
            for (i in lineToks.indices.reversed()) {
                if (lineToks[i].space) continue
                width = widths.subList(0, i + 1).sum()
                break
            }
            val maxSize = lineToks.maxOfOrNull { it.size } ?: (defaultSize * scale)
            Line(
                toks = lineToks,
                widths = widths,
                width = width,
                height = maxSize * LEADING * leadingFactor,
                maxSize = maxSize,
                lastInPara = index == raw.lastIndex
            )
        }
    }

    // ------------------------------------------------------------------ line rendering

    private fun renderLine(
        cs: PDPageContentStream,
        line: Line,
        leftX: Float,
        availWidth: Float,
        baselineFromBottom: Float,
        align: Int,
        defaultColor: FloatArray,
        pageHeightPt: Float = 0f,
        linkSink: MutableList<PptxLink>? = null
    ) {
        val leftover = (availWidth - line.width).coerceAtLeast(0f)
        val startX = leftX + when (align) {
            1 -> leftover / 2f
            2 -> leftover
            else -> 0f
        }
        var justifyExtra = 0f
        if (align == 3 && !line.lastInPara) {
            var spaces = 0
            for (tok in line.toks) {
                if (tok.space) spaces++
            }
            if (spaces > 0) justifyExtra = leftover / spaces
        }

        // Clickable rectangles for hyperlink runs, using the same advance math as the
        // draw pass below so rects land exactly under their text.
        if (linkSink != null && pageHeightPt > 0f) {
            var penX = startX
            val linkTopY = pageHeightPt - baselineFromBottom - line.maxSize * 0.8f
            for (i in line.toks.indices) {
                val tok = line.toks[i]
                val url = tok.run.linkUrl
                if (url != null && !tok.newline && tok.text.isNotBlank()) {
                    linkSink.add(
                        PptxLink(
                            penX, linkTopY,
                            line.widths[i].coerceAtLeast(1f),
                            line.height.coerceAtLeast(1f),
                            url
                        )
                    )
                }
                penX += line.widths[i] + if (tok.space) justifyExtra else 0f
            }
        }

        fun drawTextPass(dx: Float, dy: Float, shadowPass: Boolean) {
            cs.beginText()
            cs.newLineAtOffset(startX + dx, baselineFromBottom + dy)
            var firstDrawn = true
            var lastDrawnX = 0f
            var cumX = 0f
            var curFont: PDType1Font? = null
            var curSize = -1f
            var curSpacing = -1f
            var curColorKey: String? = null
            if (shadowPass) cs.setNonStrokingColor(0.45f, 0.45f, 0.45f)
            for (i in line.toks.indices) {
                val tok = line.toks[i]
                val advance = line.widths[i] + if (tok.space) justifyExtra else 0f
                val drawThis = !tok.newline && tok.text.isNotEmpty() &&
                    (!shadowPass || tok.run.shadow)
                if (drawThis) {
                    if (!firstDrawn) cs.newLineAtOffset(cumX - lastDrawnX, 0f)
                    firstDrawn = false
                    lastDrawnX = cumX
                    val font = fontFor(tok.bold, tok.run.italic, tok.family)
                    if (font !== curFont || tok.size != curSize) {
                        cs.setFont(font, tok.size)
                        curFont = font
                        curSize = tok.size
                    }
                    if (tok.run.charSpacingPt != curSpacing) {
                        cs.setCharacterSpacing(tok.run.charSpacingPt)
                        curSpacing = tok.run.charSpacingPt
                    }
                    if (!shadowPass) {
                        val colorKey = tok.run.colorHex ?: ""
                        if (colorKey != curColorKey) {
                            val rgb = resolveColor(tok.run, defaultColor)
                            cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                            curColorKey = colorKey
                        }
                    }
                    cs.showText(tok.text)
                }
                cumX += advance
            }
            cs.endText()
        }

        // Runs with a shadow effect get a grey offset copy underneath (text shading).
        if (line.toks.any { it.run.shadow }) drawTextPass(1.2f, -1.2f, true)
        drawTextPass(0f, 0f, false)

        // Underlines, drawn as rules just below the baseline
        var x = startX
        for (i in line.toks.indices) {
            val tok = line.toks[i]
            val advance = if (tok.newline) 0f else line.widths[i] + if (tok.space) justifyExtra else 0f
            if ((tok.run.underline || tok.run.strike) && !tok.newline && !tok.space && tok.text.isNotEmpty()) {
                val rgb = resolveColor(tok.run, defaultColor)
                cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.setLineWidth((tok.size * 0.07f).coerceAtLeast(0.5f))
                val y = if (tok.run.strike) baselineFromBottom + tok.size * 0.32f else baselineFromBottom - tok.size * 0.14f
                cs.moveTo(x, y)
                cs.lineTo(x + line.widths[i], y)
                cs.stroke()
            }
            x += advance
        }
    }

    private fun drawLabel(
        cs: PDPageContentStream,
        label: String,
        rightEdgeX: Float,
        baselineFromBottom: Float,
        size: Float,
        color: FloatArray
    ) {
        val font = fontFor(false, false)
        val clean = sanitizeForStandardFont(label)
            .replace("\n", " ").replace("\r", "").replace("\t", " ")
        val w = measureText(clean, font, size)
        cs.beginText()
        cs.setFont(font, size)
        cs.setNonStrokingColor(color[0], color[1], color[2])
        cs.newLineAtOffset(rightEdgeX - w, baselineFromBottom)
        cs.showText(clean)
        cs.endText()
    }

    // ------------------------------------------------------------------ images

    /** Intrinsic size in points assuming 96 dpi (OOXML editors' CSS pixel size). */
    private fun intrinsicPtSize(bytes: ByteArray): Pair<Float, Float>? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        return (opts.outWidth * 0.75f) to (opts.outHeight * 0.75f)
    }

    /**
     * Downscales very large images (e.g. scanned pages) to at most 2048px on a side and
     * re-encodes as JPEG, so converted PDFs stay light and open fast. Small images and
     * anything that fails to decode are embedded as-is.
     */
    private fun prepareImageBytes(bytes: ByteArray): ByteArray {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return bytes
            val largest = maxOf(bounds.outWidth, bounds.outHeight)
            if (largest <= 2048 && bytes.size <= 2 * 1024 * 1024) return bytes
            var sample = 1
            while (largest / (sample * 2) >= 2048) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return bytes
            try {
                val toEncode = if (bmp.hasAlpha()) {
                    val copy = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(copy)
                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(bmp, 0f, 0f, null)
                    copy
                } else {
                    bmp
                }
                val out = ByteArrayOutputStream()
                toEncode.compress(Bitmap.CompressFormat.JPEG, 85, out)
                if (toEncode !== bmp) toEncode.recycle()
                out.toByteArray().takeIf { it.isNotEmpty() } ?: bytes
            } finally {
                bmp.recycle()
            }
        } catch (_: Exception) {
            bytes
        }
    }

    private fun drawImage(
        cs: PDPageContentStream,
        document: PDDocument,
        bytes: ByteArray,
        cacheKey: String,
        cache: MutableMap<String, PDImageXObject>,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float
    ) {
        val cached = cache[cacheKey]
        val image = cached ?: try {
            PDImageXObject.createFromByteArray(document, prepareImageBytes(bytes), cacheKey)
        } catch (_: Exception) {
            // Windows metafiles (EMF/WMF) cannot be rasterized; draw them as vectors.
            runCatching {
                MetafileRenderer.draw(cs, document, bytes, x, pageHeight - yTop, w, h)
            }
            return
        }
        if (cached == null) cache[cacheKey] = image
        cs.drawImage(image, x, pageHeight - (yTop + h), w, h)
    }

    /**
     * Draws an image into the frame (x, yTop, w, h), honouring source crop fractions
     * (the uncropped remainder fills the frame, the rest is clipped) and the shape's
     * rotation/flips about the frame centre — as PowerPoint renders pictures.
     */
    private fun drawImagePlaced(
        cs: PDPageContentStream,
        document: PDDocument,
        bytes: ByteArray,
        cacheKey: String,
        cache: MutableMap<String, PDImageXObject>,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        rotationDeg: Float = 0f,
        flipH: Boolean = false,
        flipV: Boolean = false,
        cropL: Float = 0f,
        cropT: Float = 0f,
        cropR: Float = 0f,
        cropB: Float = 0f
    ) {
        val cached = cache[cacheKey]
        val image = cached ?: try {
            PDImageXObject.createFromByteArray(document, prepareImageBytes(bytes), cacheKey)
        } catch (_: Exception) {
            drawMetafilePlaced(
                cs, document, bytes, x, yTop, w, h, pageHeight,
                rotationDeg, flipH, flipV, cropL, cropT, cropR, cropB
            )
            return
        }
        if (cached == null) cache[cacheKey] = image
        val cropped = cropL > 0f || cropT > 0f || cropR > 0f || cropB > 0f
        val fullW = if (cropped) w / (1f - cropL - cropR).coerceAtLeast(0.05f) else w
        val fullH = if (cropped) h / (1f - cropT - cropB).coerceAtLeast(0.05f) else h
        val ix = x - cropL * fullW
        val iyTop = yTop - cropT * fullH
        if (cropped) {
            cs.saveGraphicsState()
            cs.addRect(x, pageHeight - (yTop + h), w, h)
            cs.clip()
        }
        if (rotationDeg == 0f && !flipH && !flipV) {
            cs.drawImage(image, ix, pageHeight - (iyTop + fullH), fullW, fullH)
        } else {
            // PDF y grows up, so a clockwise on-screen rotation is a negative angle here.
            val phi = -Math.toRadians(rotationDeg.toDouble()).toFloat()
            val sx = if (flipH) -1f else 1f
            val sy = if (flipV) -1f else 1f
            val c = cos(phi)
            val sn = sin(phi)
            val cx = x + w / 2f
            val cy = pageHeight - (yTop + h / 2f)
            val pcx = ix + fullW / 2f
            val pcy = pageHeight - (iyTop + fullH / 2f)
            val a = c * sx * fullW
            val b = sn * sx * fullW
            val cc = -sn * sy * fullH
            val d = c * sy * fullH
            val rcx = cx + c * sx * (pcx - cx) - sn * sy * (pcy - cy)
            val rcy = cy + sn * sx * (pcx - cx) + c * sy * (pcy - cy)
            val e = rcx - 0.5f * (a + cc)
            val f = rcy - 0.5f * (b + d)
            cs.drawImage(image, Matrix(a, b, cc, d, e, f))
        }
        if (cropped) cs.restoreGraphicsState()
    }

    /**
     * Vector fallback for EMF/WMF pictures, which Android cannot rasterize.
     * Mirrors [drawImagePlaced]: the uncropped picture fills the expanded
     * rect, is clipped to the frame when cropped, and rotated/flipped about
     * the frame centre. [MetafileRenderer] emits absolute user-space
     * coordinates, so the frame transform is applied as an outer CTM.
     */
    private fun drawMetafilePlaced(
        cs: PDPageContentStream,
        document: PDDocument,
        bytes: ByteArray,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        rotationDeg: Float = 0f,
        flipH: Boolean = false,
        flipV: Boolean = false,
        cropL: Float = 0f,
        cropT: Float = 0f,
        cropR: Float = 0f,
        cropB: Float = 0f
    ) {
        val cropped = cropL > 0f || cropT > 0f || cropR > 0f || cropB > 0f
        val fullW = if (cropped) w / (1f - cropL - cropR).coerceAtLeast(0.05f) else w
        val fullH = if (cropped) h / (1f - cropT - cropB).coerceAtLeast(0.05f) else h
        val ix = x - cropL * fullW
        val iyTop = yTop - cropT * fullH
        if (cropped) {
            cs.saveGraphicsState()
            cs.addRect(x, pageHeight - (yTop + h), w, h)
            cs.clip()
        }
        if (rotationDeg == 0f && !flipH && !flipV) {
            runCatching {
                MetafileRenderer.draw(cs, document, bytes, ix, pageHeight - iyTop, fullW, fullH)
            }
        } else {
            // Same centre-based rotation/flip as drawImagePlaced, expressed
            // as an affine map in PDF coords applied around the frame centre.
            val phi = -Math.toRadians(rotationDeg.toDouble()).toFloat()
            val sx = if (flipH) -1f else 1f
            val sy = if (flipV) -1f else 1f
            val c = cos(phi)
            val sn = sin(phi)
            val cx = x + w / 2f
            val cy = pageHeight - (yTop + h / 2f)
            val aL = c * sx
            val bL = sn * sx
            val cL = -sn * sy
            val dL = c * sy
            val eL = cx - (aL * cx + cL * cy)
            val fL = cy - (bL * cx + dL * cy)
            cs.saveGraphicsState()
            try {
                cs.transform(Matrix(aL, bL, cL, dL, eL, fL))
                runCatching {
                    MetafileRenderer.draw(cs, document, bytes, ix, pageHeight - iyTop, fullW, fullH)
                }
            } finally {
                cs.restoreGraphicsState()
            }
        }
        if (cropped) cs.restoreGraphicsState()
    }

    // ------------------------------------------------------------------ drawing helpers

    private fun drawTextAt(
        cs: PDPageContentStream,
        text: String,
        xLeft: Float,
        baselineFromBottom: Float,
        size: Float,
        bold: Boolean,
        color: FloatArray,
        family: String? = null,
        align: Int = 0,
        width: Float = 0f
    ) {
        val clean = sanitizeForStandardFont(text)
            .replace("\n", " ").replace("\r", "").replace("\t", " ")
        if (clean.isBlank()) return
        val font = fontFor(bold, false, family)
        val w = measureText(clean, font, size)
        val startX = when (align) {
            1 -> xLeft + (width - w) / 2f
            2 -> xLeft + width - w
            else -> xLeft
        }
        cs.beginText()
        cs.setFont(font, size)
        cs.setNonStrokingColor(color[0], color[1], color[2])
        cs.newLineAtOffset(startX, baselineFromBottom)
        cs.showText(clean)
        cs.endText()
    }

    private fun colorAtStops(stops: List<Pair<Float, String>>, pos: Float): FloatArray {
        if (stops.isEmpty()) return BLACK
        val sorted = stops.sortedBy { it.first }
        if (pos <= sorted.first().first) return hexRgb(sorted.first().second) ?: BLACK
        if (pos >= sorted.last().first) return hexRgb(sorted.last().second) ?: BLACK
        for (i in 0 until sorted.lastIndex) {
            val (p0, h0) = sorted[i]
            val (p1, h1) = sorted[i + 1]
            if (pos in p0..p1) {
                val c0 = hexRgb(h0) ?: BLACK
                val c1 = hexRgb(h1) ?: BLACK
                val t = if (p1 > p0) (pos - p0) / (p1 - p0) else 0f
                return FloatArray(3) { c0[it] + (c1[it] - c0[it]) * t }
            }
        }
        return hexRgb(sorted.last().second) ?: BLACK
    }

    private fun drawGradientRect(
        cs: PDPageContentStream,
        stops: List<Pair<Float, String>>,
        angleDeg: Float,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        radial: Boolean = false
    ) {
        if (stops.isEmpty() || w <= 0f || h <= 0f) return
        if (radial) {
            // Concentric bands: centre takes the first stop, the rim the last.
            cs.saveGraphicsState()
            cs.addRect(x, pageHeight - (yTop + h), w, h)
            cs.clip()
            val cx = x + w / 2f
            val cyBottom = pageHeight - (yTop + h / 2f)
            val maxR = kotlin.math.hypot(w / 2f, h / 2f)
            val bands = 32
            for (i in bands downTo 1) {
                val rgb = colorAtStops(stops, 1f - (i - 0.5f) / bands)
                drawCircleFill(cs, cx, cyBottom, maxR * i / bands, rgb)
            }
            cs.restoreGraphicsState()
            return
        }
        val norm = ((angleDeg % 360f) + 360f) % 360f
        val alongX = kotlin.math.abs(kotlin.math.cos(Math.toRadians(norm.toDouble())))
            .toFloat() >= kotlin.math.abs(kotlin.math.sin(Math.toRadians(norm.toDouble()))).toFloat()
        val bands = 40
        for (i in 0 until bands) {
            val rgb = colorAtStops(stops, (i + 0.5f) / bands)
            cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
            if (alongX) {
                cs.addRect(x + w * i / bands, pageHeight - (yTop + h), w / bands, h)
            } else {
                val bandTop = yTop + h * i / bands
                cs.addRect(x, pageHeight - (bandTop + h / bands), w, h / bands)
            }
            cs.fill()
        }
    }

    /** Paints a pattern fill (background colour + foreground hatch) inside a rect; caller clips. */
    private fun fillPatternRect(
        cs: PDPageContentStream,
        fill: PptxFill.Pattern,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float
    ) {
        if (w <= 0f || h <= 0f) return
        val bg = hexRgb(fill.bgHex) ?: WHITE
        cs.setNonStrokingColor(bg[0], bg[1], bg[2])
        cs.addRect(x, pageHeight - (yTop + h), w, h)
        cs.fill()
        val fg = hexRgb(fill.hex) ?: BLACK
        cs.setStrokingColor(fg[0], fg[1], fg[2])
        cs.setLineWidth(1f)
        val preset = fill.preset.lowercase()
        val step = 7f
        when {
            "horz" in preset -> {
                var yy = yTop
                while (yy <= yTop + h) {
                    cs.moveTo(x, pageHeight - yy)
                    cs.lineTo(x + w, pageHeight - yy)
                    yy += step
                }
            }
            "vert" in preset -> {
                var xx = x
                while (xx <= x + w) {
                    cs.moveTo(xx, pageHeight - yTop)
                    cs.lineTo(xx, pageHeight - (yTop + h))
                    xx += step
                }
            }
            else -> {
                var o = -h
                while (o <= w) {
                    cs.moveTo(x + o, pageHeight - yTop)
                    cs.lineTo(x + o + h, pageHeight - (yTop + h))
                    o += step
                }
            }
        }
        cs.stroke()
    }

    private fun drawSlideBackground(
        cs: PDPageContentStream,
        document: PDDocument,
        model: PptxModel,
        slide: PptxSlide,
        imageCache: MutableMap<String, PDImageXObject>
    ) {
        when (val bg = slide.background) {
            null, PptxFill.None -> Unit
            is PptxFill.Solid -> {
                val rgb = hexRgb(bg.hex) ?: return
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.addRect(0f, 0f, model.pageWidthPt, model.pageHeightPt)
                cs.fill()
            }
            is PptxFill.Gradient -> drawGradientRect(
                cs, bg.stops, bg.angleDeg, 0f, 0f,
                model.pageWidthPt, model.pageHeightPt, model.pageHeightPt
            )
            is PptxFill.Picture -> {
                val bytes = model.media[bg.mediaPath] ?: return
                drawImage(
                    cs, document, bytes, bg.mediaPath, imageCache,
                    0f, 0f, model.pageWidthPt, model.pageHeightPt, model.pageHeightPt
                )
            }
            is PptxFill.Pattern -> fillPatternRect(
                cs, bg, 0f, 0f, model.pageWidthPt, model.pageHeightPt, model.pageHeightPt
            )
        }
    }

    private fun presetSegs(
        geometry: String,
        adjs: Map<String, Float> = emptyMap(),
        w: Float = 0f,
        h: Float = 0f
    ): List<PathSeg> {
        // Full ECMA-376 preset definitions (guide formulas evaluated per
        // instance) cover most shapes; hand-coded branches below remain as
        // fallback for basic geometries the definitions omit.
        PresetGeometry.segs(geometry, adjs, w, h)?.let { return it }
        fun poly(points: List<Pair<Float, Float>>): List<PathSeg> {
            if (points.isEmpty()) return emptyList()
            val segs = ArrayList<PathSeg>()
            segs.add(PathSeg.MoveTo(points[0].first, points[0].second))
            for (i in 1 until points.size) segs.add(PathSeg.LineTo(points[i].first, points[i].second))
            segs.add(PathSeg.Close)
            return segs
        }
        fun regular(n: Int, rotationDeg: Double = -90.0): List<Pair<Float, Float>> =
            (0 until n).map { i ->
                val a = Math.toRadians(rotationDeg + i * 360.0 / n)
                (0.5f + 0.5f * kotlin.math.cos(a).toFloat()) to (0.5f + 0.5f * kotlin.math.sin(a).toFloat())
            }
        return when (geometry) {
            "ellipse", "circle" -> {
                val k = 0.5523f
                listOf(
                    PathSeg.MoveTo(1f, 0.5f),
                    PathSeg.CurveTo(1f, 0.5f - k, 0.5f + k, 0f, 0.5f, 0f),
                    PathSeg.CurveTo(0.5f - k, 0f, 0f, 0.5f - k, 0f, 0.5f),
                    PathSeg.CurveTo(0f, 0.5f + k, 0.5f - k, 1f, 0.5f, 1f),
                    PathSeg.CurveTo(0.5f + k, 1f, 1f, 0.5f + k, 1f, 0.5f),
                    PathSeg.Close
                )
            }
            "roundRect", "round2SameRect", "roundSameRect" -> {
                // adj1 is the corner radius as a fraction of the smaller side; the
                // unit-space radii differ per axis unless the box is square.
                val adj = (adjs["adj1"] ?: 16667f) / 100000f
                val minDim = minOf(w, h)
                val rx = if (w > 0f) (adj * minDim / w).coerceIn(0f, 0.5f) else adj.coerceIn(0f, 0.5f)
                val ry = if (h > 0f) (adj * minDim / h).coerceIn(0f, 0.5f) else adj.coerceIn(0f, 0.5f)
                val krx = rx * 0.5523f
                val kry = ry * 0.5523f
                listOf(
                    PathSeg.MoveTo(rx, 0f),
                    PathSeg.LineTo(1f - rx, 0f),
                    PathSeg.CurveTo(1f - rx + krx, 0f, 1f, kry, 1f, ry),
                    PathSeg.LineTo(1f, 1f - ry),
                    PathSeg.CurveTo(1f, 1f - ry + kry, 1f - rx + krx, 1f, 1f - rx, 1f),
                    PathSeg.LineTo(rx, 1f),
                    PathSeg.CurveTo(rx - krx, 1f, 0f, 1f - kry, 0f, 1f - ry),
                    PathSeg.LineTo(0f, ry),
                    PathSeg.CurveTo(0f, ry - kry, rx - krx, 0f, rx, 0f),
                    PathSeg.Close
                )
            }
            "diamond" -> poly(listOf(0.5f to 0f, 1f to 0.5f, 0.5f to 1f, 0f to 0.5f))
            "triangle", "isoTriangle" -> poly(listOf(0.5f to 0f, 1f to 1f, 0f to 1f))
            "rtTriangle" -> poly(listOf(0f to 0f, 1f to 1f, 0f to 1f))
            "pentagon" -> poly(regular(5))
            "hexagon" -> poly(regular(6, 0.0))
            "heptagon" -> poly(regular(7))
            "octagon" -> poly(regular(8))
            "star4" -> poly(
                listOf(
                    0.5f to 0f, 0.62f to 0.38f, 1f to 0.5f, 0.62f to 0.62f,
                    0.5f to 1f, 0.38f to 0.62f, 0f to 0.5f, 0.38f to 0.38f
                )
            )
            "star5" -> {
                val pts = ArrayList<Pair<Float, Float>>()
                for (i in 0 until 10) {
                    val r = if (i % 2 == 0) 0.5f else 0.21f
                    val a = Math.toRadians(-90.0 + i * 36.0)
                    pts.add((0.5f + r * kotlin.math.cos(a).toFloat()) to (0.5f + r * kotlin.math.sin(a).toFloat()))
                }
                poly(pts)
            }
            "rightArrow" -> poly(
                listOf(
                    0f to 0.25f, 0.55f to 0.25f, 0.55f to 0f, 1f to 0.5f,
                    0.55f to 1f, 0.55f to 0.75f, 0f to 0.75f
                )
            )
            "leftArrow" -> poly(
                listOf(
                    1f to 0.25f, 0.45f to 0.25f, 0.45f to 0f, 0f to 0.5f,
                    0.45f to 1f, 0.45f to 0.75f, 1f to 0.75f
                )
            )
            "upArrow" -> poly(
                listOf(
                    0.25f to 1f, 0.25f to 0.45f, 0f to 0.45f, 0.5f to 0f,
                    1f to 0.45f, 0.75f to 0.45f, 0.75f to 1f
                )
            )
            "downArrow" -> poly(
                listOf(
                    0.25f to 0f, 0.25f to 0.55f, 0f to 0.55f, 0.5f to 1f,
                    1f to 0.55f, 0.75f to 0.55f, 0.75f to 0f
                )
            )
            "chevron" -> poly(
                listOf(0f to 0.15f, 0.7f to 0.15f, 1f to 0.5f, 0.7f to 0.85f, 0f to 0.85f, 0.3f to 0.5f)
            )
            "parallelogram" -> poly(listOf(0.25f to 0f, 1f to 0f, 0.75f to 1f, 0f to 1f))
            "trapezoid" -> poly(listOf(0.2f to 0f, 0.8f to 0f, 1f to 1f, 0f to 1f))
            "line" -> listOf(PathSeg.MoveTo(0f, 0.5f), PathSeg.LineTo(1f, 0.5f))
            else -> poly(listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f))
        }
    }

    private fun traceSegments(
        cs: PDPageContentStream,
        segs: List<PathSeg>,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        flipH: Boolean,
        flipV: Boolean,
        rotDeg: Float
    ) {
        if (segs.isEmpty()) return
        val rad = Math.toRadians(rotDeg.toDouble())
        val cosR = kotlin.math.cos(rad).toFloat()
        val sinR = kotlin.math.sin(rad).toFloat()
        val cx = x + w / 2f
        val cy = yTop + h / 2f
        fun pt(nx: Float, ny: Float): Pair<Float, Float> {
            var px = x + (if (flipH) 1f - nx else nx) * w
            var py = yTop + (if (flipV) 1f - ny else ny) * h
            if (rotDeg != 0f) {
                val dx = px - cx
                val dy = py - cy
                px = cx + dx * cosR - dy * sinR
                py = cy + dx * sinR + dy * cosR
            }
            return px to (pageHeight - py)
        }
        for (seg in segs) {
            when (seg) {
                is PathSeg.MoveTo -> {
                    val (px, py) = pt(seg.x, seg.y)
                    cs.moveTo(px, py)
                }
                is PathSeg.LineTo -> {
                    val (px, py) = pt(seg.x, seg.y)
                    cs.lineTo(px, py)
                }
                is PathSeg.CurveTo -> {
                    val (x1, y1) = pt(seg.x1, seg.y1)
                    val (x2, y2) = pt(seg.x2, seg.y2)
                    val (px, py) = pt(seg.x, seg.y)
                    cs.curveTo(x1, y1, x2, y2, px, py)
                }
                PathSeg.Close -> cs.closePath()
            }
        }
    }

    private fun drawShapeFill(
        cs: PDPageContentStream,
        document: PDDocument,
        media: Map<String, ByteArray>,
        imageCache: MutableMap<String, PDImageXObject>,
        fill: PptxFill?,
        lineHex: String?,
        lineWidthPt: Float,
        geometry: String,
        pathSegs: List<PathSeg>,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        rotationDeg: Float = 0f,
        flipH: Boolean = false,
        flipV: Boolean = false,
        lineDash: List<Float> = emptyList(),
        hasShadow: Boolean = false,
        adjs: Map<String, Float> = emptyMap()
    ) {
        if (w <= 0f && h <= 0f) return
        val segs = if (pathSegs.isNotEmpty()) pathSegs else presetSegs(geometry, adjs, w, h)
        val isLine = geometry == "line"
        fun traceShadow() {
            if (!hasShadow || isLine) return
            traceSegments(cs, segs, x + 3f, yTop + 3f, w, h, pageHeight, flipH, flipV, rotationDeg)
            cs.setNonStrokingColor(0.55f, 0.55f, 0.55f)
            cs.fill()
        }
        if (!isLine && fill is PptxFill.Picture) {
            traceShadow()
            val bytes = media[fill.mediaPath]
            if (bytes != null && w > 0f && h > 0f) {
                // Clip the picture to the shape outline (ellipses, stars, …) instead
                // of spilling a rectangle over the slide.
                cs.saveGraphicsState()
                traceSegments(cs, segs, x, yTop, w, h, pageHeight, flipH, flipV, rotationDeg)
                cs.clip()
                drawImagePlaced(
                    cs, document, bytes, fill.mediaPath, imageCache, x, yTop, w, h, pageHeight,
                    rotationDeg, flipH, flipV
                )
                cs.restoreGraphicsState()
            }
        } else if (!isLine) {
            when (fill) {
                is PptxFill.Solid -> hexRgb(fill.hex)?.let { rgb ->
                    traceShadow()
                    traceSegments(cs, segs, x, yTop, w, h, pageHeight, flipH, flipV, rotationDeg)
                    cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                    cs.fill()
                }
                is PptxFill.Gradient -> {
                    traceShadow()
                    cs.saveGraphicsState()
                    traceSegments(cs, segs, x, yTop, w, h, pageHeight, flipH, flipV, rotationDeg)
                    cs.clip()
                    drawGradientRect(cs, fill.stops, fill.angleDeg, x, yTop, w, h, pageHeight, fill.radial)
                    cs.restoreGraphicsState()
                }
                is PptxFill.Pattern -> {
                    traceShadow()
                    cs.saveGraphicsState()
                    traceSegments(cs, segs, x, yTop, w, h, pageHeight, flipH, flipV, rotationDeg)
                    cs.clip()
                    fillPatternRect(cs, fill, x, yTop, w, h, pageHeight)
                    cs.restoreGraphicsState()
                }
                else -> Unit
            }
        }
        if (lineHex != null) {
            val rgb = hexRgb(lineHex) ?: BLACK
            traceSegments(cs, segs, x, yTop, w, h, pageHeight, flipH, flipV, rotationDeg)
            cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
            cs.setLineWidth(lineWidthPt.coerceAtLeast(0.5f))
            if (lineDash.isNotEmpty()) cs.setLineDashPattern(lineDash.toFloatArray(), 0f)
            cs.stroke()
            if (lineDash.isNotEmpty()) cs.setLineDashPattern(floatArrayOf(), 0f)
        }
    }

    private fun drawCircleFill(
        cs: PDPageContentStream,
        cx: Float,
        cyBottom: Float,
        r: Float,
        rgb: FloatArray
    ) {
        if (r <= 0f) return
        val k = r * 0.5523f
        cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
        cs.moveTo(cx + r, cyBottom)
        cs.curveTo(cx + r, cyBottom + k, cx + k, cyBottom + r, cx, cyBottom + r)
        cs.curveTo(cx - k, cyBottom + r, cx - r, cyBottom + k, cx - r, cyBottom)
        cs.curveTo(cx - r, cyBottom - k, cx - k, cyBottom - r, cx, cyBottom - r)
        cs.curveTo(cx + k, cyBottom - r, cx + r, cyBottom - k, cx + r, cyBottom)
        cs.closePath()
        cs.fill()
    }

    private val CHART_PALETTE = listOf(
        "4472C4", "ED7D31", "A5A5A5", "FFC000", "5B9BD5", "70AD47", "264478", "9E480E"
    )

    private fun seriesColor(series: ChartSeries, index: Int): FloatArray =
        series.colorHex?.let(::hexRgb) ?: hexRgb(CHART_PALETTE[index % CHART_PALETTE.size]) ?: BLACK

    private fun drawChart(
        cs: PDPageContentStream,
        chart: OfficeChart,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        defaultColor: FloatArray
    ) {
        if (w <= 0f || h <= 0f) return
        var plotTop = yTop + 6f
        if (!chart.title.isNullOrBlank()) {
            drawTextAt(
                cs, chart.title, x, pageHeight - (yTop + 17f), 14f, true, defaultColor,
                align = 1, width = w
            )
            plotTop = yTop + 24f
        }
        val legendH = if (chart.series.size > 1) 16f else 0f
        val plotBottom = yTop + h - legendH
        val plotH = (plotBottom - plotTop).coerceAtLeast(20f)
        val plotX = x + 6f
        val plotW = (w - 12f).coerceAtLeast(20f)

        fun drawLegend() {
            if (legendH <= 0f) return
            var lx = x + 8f
            val lyTop = plotBottom + 4f
            chart.series.forEachIndexed { idx, series ->
                if (lx > x + w - 30f) return@forEachIndexed
                val rgb = seriesColor(series, idx)
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.addRect(lx, pageHeight - (lyTop + 8f), 9f, 8f)
                cs.fill()
                val label = series.name.ifBlank { "Series ${idx + 1}" }
                drawTextAt(cs, label, lx + 12f, pageHeight - (lyTop + 8f), 9f, false, defaultColor)
                lx += measureText(sanitizeForStandardFont(label), fontFor(false, false), 9f) + 24f
            }
        }

        when (chart.type) {
            ChartType.PIE, ChartType.DOUGHNUT -> {
                val series = chart.series.firstOrNull() ?: return
                val values = series.values
                val total = values.sum().coerceAtLeast(0.0)
                if (total <= 0.0) return
                val cats = chart.categories.ifEmpty { series.categories }
                val radius = (minOf(plotW, plotH) / 2f * 0.86f).coerceAtLeast(6f)
                val cx = plotX + plotW / 2f
                val cyTop = plotTop + plotH / 2f
                val cyBottom = pageHeight - cyTop
                var angle = 90.0 // degrees, PDF coords (CCW positive); slices go clockwise
                values.forEachIndexed { idx, value ->
                    val sweep = value / total * 360.0
                    val endAngle = angle - sweep
                    val rgb = if (chart.series.size == 1 && series.colorHex == null) {
                        hexRgb(CHART_PALETTE[idx % CHART_PALETTE.size]) ?: BLACK
                    } else {
                        seriesColor(series, idx)
                    }
                    cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                    cs.moveTo(cx, cyBottom)
                    var a = angle
                    while (a > endAngle) {
                        val step = maxOf(endAngle, a - 6.0)
                        val rad = Math.toRadians(step)
                        cs.lineTo(
                            cx + radius * kotlin.math.cos(rad).toFloat(),
                            cyBottom + radius * kotlin.math.sin(rad).toFloat()
                        )
                        a = step
                    }
                    cs.closePath()
                    cs.fill()
                    if (chart.type == ChartType.DOUGHNUT) {
                        val inner = radius * 0.55f
                        cs.setNonStrokingColor(1f, 1f, 1f)
                        drawCircleFill(cs, cx, cyBottom, inner, WHITE)
                    }
                    val midRad = Math.toRadians((angle + endAngle) / 2.0)
                    val labelR = radius * 1.18f
                    val lx = cx + labelR * kotlin.math.cos(midRad).toFloat()
                    val lyBottom = cyBottom + labelR * kotlin.math.sin(midRad).toFloat()
                    val label = cats.getOrElse(idx) { "" }
                    if (label.isNotBlank()) {
                        drawTextAt(cs, label, lx - 30f, lyBottom, 9f, false, defaultColor, align = 1, width = 60f)
                    }
                    angle = endAngle
                }
                drawLegend()
                return
            }
            ChartType.SCATTER -> {
                var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
                var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
                for (s in chart.series) {
                    for (v in s.xs) { minX = minOf(minX, v); maxX = maxOf(maxX, v) }
                    for (v in s.values) { minY = minOf(minY, v); maxY = maxOf(maxY, v) }
                }
                if (minX == Double.MAX_VALUE) return
                if (maxX == minX) maxX = minX + 1.0
                if (maxY == minY) maxY = minY + 1.0
                val axisBottom = plotTop + plotH
                cs.setStrokingColor(0.6f, 0.6f, 0.6f)
                cs.setLineWidth(0.7f)
                cs.moveTo(plotX, pageHeight - axisBottom)
                cs.lineTo(plotX + plotW, pageHeight - axisBottom)
                cs.stroke()
                cs.moveTo(plotX, pageHeight - plotTop)
                cs.lineTo(plotX, pageHeight - axisBottom)
                cs.stroke()
                chart.series.forEachIndexed { sIdx, series ->
                    val rgb = seriesColor(series, sIdx)
                    val n = minOf(series.xs.size, series.values.size)
                    for (i in 0 until n) {
                        val px = plotX + ((series.xs[i] - minX) / (maxX - minX)).toFloat() * plotW
                        val pyBottom = pageHeight -
                            (axisBottom - ((series.values[i] - minY) / (maxY - minY)).toFloat() * plotH)
                        drawCircleFill(cs, px, pyBottom, 2.6f, rgb)
                    }
                }
                drawLegend()
                return
            }
            else -> Unit
        }

        // Bar / column / line / area
        val maxVal = (chart.series.maxOfOrNull { s -> s.values.maxOrNull() ?: 0.0 } ?: 0.0)
            .coerceAtLeast(0.0)
        val niceMax = if (maxVal <= 0.0) 1.0 else maxVal * 1.15
        val cats = chart.categories.ifEmpty {
            chart.series.firstOrNull { it.categories.isNotEmpty() }?.categories ?: emptyList()
        }
        val groups = maxOf(
            cats.size,
            chart.series.maxOfOrNull { it.values.size } ?: 0,
            1
        )
        val axisBottom = plotTop + plotH
        val gray = floatArrayOf(0.62f, 0.62f, 0.62f)

        if (chart.type == ChartType.BAR) {
            val labelW = minOf(90f, plotW * 0.28f)
            val chartX = plotX + labelW + 4f
            val chartW = (plotX + plotW - chartX).coerceAtLeast(10f)
            for (g in 0..4) {
                val gx = chartX + chartW * g / 4f
                cs.setStrokingColor(0.85f, 0.85f, 0.85f)
                cs.setLineWidth(0.5f)
                cs.moveTo(gx, pageHeight - plotTop)
                cs.lineTo(gx, pageHeight - axisBottom)
                cs.stroke()
                val v = niceMax * g / 4.0
                drawTextAt(
                    cs, formatChartValue(v), gx - 14f, pageHeight - (plotTop - 2f),
                    7.5f, false, gray, align = 1, width = 28f
                )
            }
            val groupH = plotH / groups
            val barH = (groupH * 0.62f / chart.series.size.coerceAtLeast(1)).coerceAtLeast(1f)
            for (gi in 0 until groups) {
                val label = (gi + 1).toString()
                val catLabel = cats.getOrElse(gi) { label }
                val midTop = plotTop + groupH * (gi + 0.5f)
                drawTextAt(cs, catLabel, plotX, pageHeight - (midTop + 3f), 9f, false, defaultColor, align = 2, width = labelW)
                chart.series.forEachIndexed { sIdx, series ->
                    val v = series.values.getOrElse(gi) { 0.0 }
                    val bw = (v / niceMax).toFloat() * chartW
                    val byTop = plotTop + groupH * gi + (groupH - barH * chart.series.size) / 2f + barH * sIdx
                    val rgb = seriesColor(series, sIdx)
                    cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                    if (bw > 0f) {
                        cs.addRect(chartX, pageHeight - (byTop + barH), bw, barH)
                        cs.fill()
                    }
                }
            }
        } else {
            val valW = 38f
            val chartX = plotX + valW
            val chartW = (plotX + plotW - chartX).coerceAtLeast(10f)
            for (g in 0..4) {
                val gyTop = plotTop + plotH * (1f - g / 4f)
                cs.setStrokingColor(0.85f, 0.85f, 0.85f)
                cs.setLineWidth(0.5f)
                cs.moveTo(chartX, pageHeight - gyTop)
                cs.lineTo(chartX + chartW, pageHeight - gyTop)
                cs.stroke()
                val v = niceMax * g / 4.0
                drawTextAt(
                    cs, formatChartValue(v), plotX, pageHeight - (gyTop + 2.5f),
                    7.5f, false, gray, align = 2, width = valW - 4f
                )
            }
            cs.setStrokingColor(0.45f, 0.45f, 0.45f)
            cs.setLineWidth(0.8f)
            cs.moveTo(chartX, pageHeight - axisBottom)
            cs.lineTo(chartX + chartW, pageHeight - axisBottom)
            cs.stroke()
            val groupW = chartW / groups
            chart.series.forEachIndexed { sIdx, series ->
                val rgb = seriesColor(series, sIdx)
                if (chart.type == ChartType.COLUMN) {
                    val slotW = groupW / chart.series.size.coerceAtLeast(1)
                    val barW = (slotW * 0.72f).coerceAtLeast(1f)
                    for (gi in 0 until groups) {
                        val v = series.values.getOrElse(gi) { 0.0 }
                        val bh = (v / niceMax).toFloat() * plotH
                        val bx = chartX + groupW * gi + slotW * sIdx + (slotW - barW) / 2f
                        cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                        if (bh > 0f) {
                            cs.addRect(bx, pageHeight - axisBottom, barW, bh)
                            cs.fill()
                        }
                    }
                } else {
                    // LINE / AREA
                    val points = (0 until groups).map { gi ->
                        val v = series.values.getOrElse(gi) { 0.0 }
                        val px = chartX + groupW * (gi + 0.5f)
                        val pyBottom = pageHeight - axisBottom + (v / niceMax).toFloat() * plotH
                        px to pyBottom
                    }
                    if (chart.type == ChartType.AREA && points.isNotEmpty()) {
                        val light = FloatArray(3) { rgb[it] + (1f - rgb[it]) * 0.62f }
                        cs.setNonStrokingColor(light[0], light[1], light[2])
                        cs.moveTo(points.first().first, pageHeight - axisBottom)
                        for ((px, py) in points) cs.lineTo(px, py)
                        cs.lineTo(points.last().first, pageHeight - axisBottom)
                        cs.closePath()
                        cs.fill()
                    }
                    if (points.isNotEmpty()) {
                        cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
                        cs.setLineWidth(1.6f)
                        cs.moveTo(points.first().first, points.first().second)
                        for ((px, py) in points.drop(1)) cs.lineTo(px, py)
                        cs.stroke()
                        for ((px, py) in points) drawCircleFill(cs, px, py, 2.6f, rgb)
                    }
                }
            }
            for (gi in 0 until groups) {
                val label = cats.getOrElse(gi) { (gi + 1).toString() }
                val gx = chartX + groupW * gi
                drawTextAt(
                    cs, label.take(16), gx + 2f, pageHeight - (axisBottom + 11f),
                    8f, false, defaultColor, align = 1, width = groupW - 4f
                )
            }
        }
        drawLegend()
    }

    private fun formatChartValue(v: Double): String {
        val av = kotlin.math.abs(v)
        return when {
            av >= 1000.0 -> {
                val s = v / 1000.0
                if (s == s.toLong().toDouble()) "${s.toLong()}k" else String.format("%.1fk", s)
            }
            v == v.toLong().toDouble() -> v.toLong().toString()
            else -> String.format("%.1f", v)
        }
    }

    private fun drawDiagram(
        cs: PDPageContentStream,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        items: List<String>
    ) {
        if (items.isEmpty() || w <= 0f || h <= 0f) return
        val gap = 8f
        val boxH = if (items.size == 1) h else ((h - gap * (items.size - 1)) / items.size).coerceAtLeast(16f)
        var cy = yTop
        items.forEachIndexed { idx, item ->
            val rgb = hexRgb(CHART_PALETTE[idx % CHART_PALETTE.size]) ?: BLACK
            val light = FloatArray(3) { rgb[it] + (1f - rgb[it]) * 0.82f }
            cs.setNonStrokingColor(light[0], light[1], light[2])
            cs.addRect(x, pageHeight - (cy + boxH), w, boxH)
            cs.fill()
            cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
            cs.setLineWidth(1f)
            cs.addRect(x, pageHeight - (cy + boxH), w, boxH)
            cs.closePath()
            cs.stroke()
            if (idx < items.lastIndex) {
                cs.moveTo(x + w / 2f, pageHeight - (cy + boxH))
                cs.lineTo(x + w / 2f, pageHeight - (cy + boxH + gap))
                cs.stroke()
            }
            val para = DocParagraph(runs = listOf(StyleRun(item)))
            var lines = buildLines(para, (w - 16f).coerceAtLeast(10f), 12f, false)
            var total = lines.sumOf { it.height.toDouble() }.toFloat()
            if (total > boxH - 10f && total > 0f) {
                lines = buildLines(
                    para, (w - 16f).coerceAtLeast(10f), 12f, false,
                    ((boxH - 10f) / total).coerceAtLeast(0.4f)
                )
                total = lines.sumOf { it.height.toDouble() }.toFloat()
            }
            var ty = cy + ((boxH - total) / 2f).coerceAtLeast(4f)
            for (line in lines) {
                renderLine(
                    cs, line,
                    leftX = x + 8f,
                    availWidth = (w - 16f).coerceAtLeast(10f),
                    baselineFromBottom = pageHeight - (ty + line.maxSize * 0.8f),
                    align = 1,
                    defaultColor = BLACK
                )
                ty += line.height
            }
            cy += boxH + gap
        }
    }

    private fun drawPlaceholderBox(
        cs: PDPageContentStream,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float,
        label: String
    ) {
        if (w <= 0f || h <= 0f) return
        cs.setNonStrokingColor(0.93f, 0.93f, 0.93f)
        cs.addRect(x, pageHeight - (yTop + h), w, h)
        cs.fill()
        cs.setStrokingColor(0.55f, 0.55f, 0.55f)
        cs.setLineWidth(1f)
        cs.addRect(x, pageHeight - (yTop + h), w, h)
        cs.closePath()
        cs.stroke()
        val gray = floatArrayOf(0.32f, 0.32f, 0.32f)
        val para = DocParagraph(runs = listOf(StyleRun(label)))
        val lines = buildLines(para, (w - 16f).coerceAtLeast(10f), 11f, false)
        val total = lines.sumOf { it.height.toDouble() }.toFloat()
        var ty = yTop + ((h - total) / 2f).coerceAtLeast(4f)
        for (line in lines) {
            renderLine(
                cs, line,
                leftX = x + 8f,
                availWidth = (w - 16f).coerceAtLeast(10f),
                baselineFromBottom = pageHeight - (ty + line.maxSize * 0.8f),
                align = 1,
                defaultColor = gray
            )
            ty += line.height
        }
    }

    private fun effIndent(para: DocParagraph): Float =
        if (para.leftIndentPt > 0f) para.leftIndentPt
        else if (para.bullet || para.numbered) 18f
        else 0f

    /** Draws flow paragraphs inside a fixed rect (DOCX shapes/text boxes), shrinking to fit. */
    private fun drawParagraphsInRect(
        cs: PDPageContentStream,
        pageHeight: Float,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        paragraphs: List<DocParagraph>,
        defaultColor: FloatArray,
        defaultSizeFor: (DocParagraph) -> Pair<Float, Boolean>
    ) {
        if (paragraphs.isEmpty() || w <= 0f || h <= 0f) return
        val availW = (w - 14.4f).coerceAtLeast(20f)
        val availH = (h - 7.2f).coerceAtLeast(10f)
        fun buildAll(scale: Float): List<List<Line>> = paragraphs.map { para ->
            val (ds, db) = defaultSizeFor(para)
            buildLines(para, availW - effIndent(para), ds, db, scale)
        }
        fun totalHeight(all: List<List<Line>>): Float =
            paragraphs.zip(all).sumOf { (para, lines) ->
                (para.spaceBeforePt + para.spaceAfterPt + lines.sumOf { it.height.toDouble() }).toDouble()
            }.toFloat()
        var allLines = buildAll(1f)
        var total = totalHeight(allLines)
        if (total > availH && total > 0f) {
            allLines = buildAll((availH / total).coerceAtLeast(0.4f))
            total = totalHeight(allLines)
        }
        var cy = yTop + 3.6f
        var counter = 0
        for ((index, para) in paragraphs.withIndex()) {
            val lines = allLines.getOrElse(index) { emptyList() }
            val indent = effIndent(para)
            val (defaultSize, _) = defaultSizeFor(para)
            val label = when {
                para.bullet -> "•"
                para.numbered -> {
                    counter++
                    formatListNumber(counter, para.numFormat, para.numSuffix)
                }
                else -> null
            }
            if (!para.numbered) counter = 0
            cy += para.spaceBeforePt
            for ((lineIndex, line) in lines.withIndex()) {
                val baselineTop = cy + line.maxSize * 0.8f
                renderLine(
                    cs, line,
                    leftX = x + 7.2f + indent,
                    availWidth = availW - indent,
                    baselineFromBottom = pageHeight - baselineTop,
                    align = para.align,
                    defaultColor = defaultColor
                )
                if (lineIndex == 0 && label != null) {
                    drawLabel(
                        cs, label,
                        rightEdgeX = x + 7.2f + indent - 6f,
                        baselineFromBottom = pageHeight - baselineTop,
                        size = defaultSize,
                        color = defaultColor
                    )
                }
                cy += line.height
            }
            cy += para.spaceAfterPt
        }
    }

    // ------------------------------------------------------------------ DOCX layout

    private fun docxDefaults(para: DocParagraph): Pair<Float, Boolean> = when (para.headingLevel) {
        1 -> 16f to true
        2 -> 13f to true
        3 -> 11.5f to true
        9 -> 26f to true
        else -> 11f to false
    }

    private fun headingSpaceBefore(level: Int): Float = when (level) {
        1 -> 14f
        2 -> 10f
        3 -> 8f
        else -> 0f
    }

    private fun headingSpaceAfter(level: Int): Float = when (level) {
        1 -> 6f
        2 -> 4f
        3 -> 3f
        9 -> 12f
        else -> 4f
    }

    private class DocxLayout(
        private val document: PDDocument,
        private val model: DocxModel
    ) {
        private val pages = ArrayList<PDPage>()
        private val imageCache = HashMap<String, PDImageXObject>()
        private val outlineEntries = ArrayList<OutlineEntry>()
        private var cs: PDPageContentStream? = null
        private var cursorTop = model.marginTopPt
        private val numberedCounters = IntArray(12)
        private val pageNotes = ArrayList<DocParagraph>()
        private var notesHeight = 0f
        private var nextNoteNo = 0
        private var floatLeftW = 0f
        private var floatRightW = 0f
        private var floatBottom = 0f
        private val commentNoById: Map<String, Int> =
            model.comments.mapIndexed { i, c -> c.id to (i + 1) }.toMap()
        private val bookmarkDests = HashMap<String, Pair<PDPage, Float>>()
        private val pendingInternalLinks = ArrayList<PendingLink>()

        /** Wrapped lines for static (no {PAGE} field) headers/footers, built once and
         *  reused on every page instead of re-tokenized/re-measured per page. */
        private val headerFooterCache =
            HashMap<Pair<Boolean, Boolean>, Pair<List<Pair<DocBlock, List<Line>?>>, Float>>()

        private data class PendingLink(val page: PDPage, val link: PptxLink)

        private val bottomLimit get() = model.pageHeightPt - model.marginBottomPt
        private val contentWidth get() = model.pageWidthPt - model.marginLeftPt - model.marginRightPt
        private val contentHeight get() = bottomLimit - model.marginTopPt
        /** Body area shrinks as footnotes accumulate at the page foot. */
        private val bodyLimit: Float
            get() = bottomLimit - if (pageNotes.isEmpty()) 0f else notesHeight + 12f
        private val atPageTop get() = cursorTop <= model.marginTopPt + 0.01f

        fun write() {
            ensurePage()
            for (block in model.blocks) {
                when (block) {
                    is DocBlock.Para -> drawPara(block.paragraph)
                    is DocBlock.Table -> drawTable(block)
                    is DocBlock.Image -> drawImageBlock(block)
                    is DocBlock.Shape -> drawShapeBlock(block)
                    is DocBlock.ChartBlock -> drawChartBlock(block)
                    is DocBlock.DiagramBlock -> drawDiagramBlock(block)
                    is DocBlock.Placeholder -> drawPlaceholderBlock(block)
                    DocBlock.PageBreak -> newPage()
                }
            }
            drawCommentsAppendix()
            finish()
            resolveInternalLinks()
            buildOutline()
        }

        private fun newPage() {
            if (cs != null && pages.isNotEmpty()) drawHeaderFooter(false)
            flushNotes()
            cs?.close()
            floatLeftW = 0f; floatRightW = 0f; floatBottom = 0f
            val page = PDPage(PDRectangle(model.pageWidthPt, model.pageHeightPt))
            document.addPage(page)
            pages.add(page)
            cs = PDPageContentStream(document, page)
            // w:background: a solid wash behind the whole page (body draws over it).
            model.backgroundHex?.let { hex ->
                hexRgb(hex)?.let { rgb ->
                    cs?.apply {
                        saveGraphicsState()
                        setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                        addRect(0f, 0f, model.pageWidthPt, model.pageHeightPt)
                        fill()
                        restoreGraphicsState()
                    }
                }
            }
            cursorTop = model.marginTopPt
            drawHeaderFooter(true)
        }

        private fun ensurePage() {
            if (pages.isEmpty()) newPage()
        }

        private fun finish() {
            ensurePage()
            if (cs != null && pages.isNotEmpty()) drawHeaderFooter(false)
            flushNotes()
            cs?.close()
            cs = null
        }

        /** Internal links (w:hyperlink w:anchor -> w:bookmarkStart) can only be wired
         *  once every bookmark's page is known, so they resolve after the full layout. */
        private fun resolveInternalLinks() {
            for (pending in pendingInternalLinks) {
                val (destPage, destTop) =
                    bookmarkDests[pending.link.url.removePrefix("#")] ?: continue
                runCatching {
                    val annot = PDAnnotationLink()
                    annot.rectangle = PDRectangle(
                        pending.link.xPt,
                        model.pageHeightPt - (pending.link.yPt + pending.link.hPt),
                        pending.link.wPt.coerceAtLeast(1f),
                        pending.link.hPt.coerceAtLeast(1f)
                    )
                    val dest = PDPageXYZDestination()
                    dest.page = destPage
                    dest.left = model.marginLeftPt.toInt()
                    dest.top = destTop.toInt()
                    dest.zoom = -1f
                    val action = PDActionGoTo()
                    action.destination = dest
                    annot.action = action
                    pending.page.annotations.add(annot)
                }
            }
        }

        /** Reviewer comments collected at the end (Word's print behaviour); paragraphs
         *  carrying comment ranges get a [n] marker pointing here. */
        private fun drawCommentsAppendix() {
            if (model.comments.isEmpty()) return
            newPage()
            drawPara(
                DocParagraph(
                    runs = listOf(StyleRun("Comments", bold = true, sizePt = 16f)),
                    headingLevel = 1
                )
            )
            model.comments.forEachIndexed { i, comment ->
                val date = comment.date.substringBefore("T").ifBlank { comment.date }
                val head = buildString {
                    append("${i + 1}. ")
                    if (comment.author.isNotBlank()) append(comment.author)
                    if (date.isNotBlank()) append(" ($date)")
                    append(": ")
                }
                drawPara(
                    DocParagraph(
                        runs = listOf(
                            StyleRun(head, bold = true),
                            StyleRun(comment.text)
                        )
                    )
                )
            }
        }

        private fun drawHeaderFooter(isHeader: Boolean) {
            val stream = cs ?: return
            if (pages.isEmpty()) return
            val pageNum = pages.size
            fun subst(para: DocParagraph): DocParagraph = para.copy(
                runs = para.runs.map { run ->
                    run.copy(
                        text = run.text
                            .replace("{PAGE}", pageNum.toString())
                            .replace("{NUMPAGES}", "")
                    )
                }
            )
            // Different first page (titlePg): page 1 uses its own header/footer when set.
            val blocks = when {
                isHeader && pageNum == 1 && model.firstHeaderBlocks.isNotEmpty() ->
                    model.firstHeaderBlocks
                !isHeader && pageNum == 1 && model.firstFooterBlocks.isNotEmpty() ->
                    model.firstFooterBlocks
                isHeader -> model.headerBlocks
                else -> model.footerBlocks
            }
            if (blocks.isEmpty()) return
            fun hasPageField(paras: List<DocParagraph>): Boolean =
                paras.any { para -> para.runs.any { run ->
                    run.text.contains("{PAGE}") || run.text.contains("{NUMPAGES}")
                } }
            val hasPageField = blocks.any { block ->
                when (block) {
                    is DocBlock.Para -> hasPageField(listOf(block.paragraph))
                    is DocBlock.Shape -> hasPageField(block.paragraphs)
                    else -> false
                }
            }
            // Static headers/footers wrap identically on every page: build once.
            // A {PAGE} field changes per page, so those rebuild with the real number
            // (caching by digit count would stamp every page with the dummy number).
            val (prepared, totalH) = if (hasPageField) {
                buildHeaderFooterLayout(blocks, pageNum.toString())
            } else {
                headerFooterCache.getOrPut(isHeader to (pageNum == 1)) {
                    buildHeaderFooterLayout(blocks, "1")
                }
            }
            if (prepared.isEmpty()) return
            var y = if (isHeader) {
                model.headerDistancePt.coerceIn(0f, model.marginTopPt)
            } else {
                model.pageHeightPt - model.footerDistancePt - totalH
            }
            for ((block, lines) in prepared) {
                when (block) {
                    is DocBlock.Para -> {
                        val para = subst(block.paragraph)
                        y += para.spaceBeforePt
                        val indent = effIndent(para)
                        for (line in lines.orEmpty()) {
                            renderLine(
                                stream, line,
                                leftX = model.marginLeftPt + indent,
                                availWidth = contentWidth - indent,
                                baselineFromBottom = model.pageHeightPt - (y + line.maxSize * 0.8f),
                                align = para.align,
                                defaultColor = BLACK
                            )
                            y += line.height
                        }
                        y += para.spaceAfterPt
                    }
                    is DocBlock.Shape -> {
                        for (line in lines.orEmpty()) {
                            renderLine(
                                stream, line,
                                leftX = model.marginLeftPt,
                                availWidth = contentWidth,
                                baselineFromBottom = model.pageHeightPt - (y + line.maxSize * 0.8f),
                                align = 0,
                                defaultColor = BLACK
                            )
                            y += line.height
                        }
                    }
                    is DocBlock.Image -> {
                        val bytes = model.media[block.mediaPath]
                        if (bytes != null) {
                            drawImage(
                                stream, document, bytes, block.mediaPath, imageCache,
                                model.marginLeftPt, y,
                                contentWidth.coerceAtMost(200f), 36f, model.pageHeightPt
                            )
                        }
                        y += 40f
                    }
                    else -> Unit
                }
            }
            if (isHeader && y > cursorTop) cursorTop = y
        }

        /** Builds the (blocks, wrapped lines) + total height for one header/footer variant. */
        private fun buildHeaderFooterLayout(
            blocks: List<DocBlock>,
            pageNumText: String
        ): Pair<List<Pair<DocBlock, List<Line>?>>, Float> {
            fun subst(para: DocParagraph): DocParagraph = para.copy(
                runs = para.runs.map { run ->
                    run.copy(
                        text = run.text
                            .replace("{PAGE}", pageNumText)
                            .replace("{NUMPAGES}", "")
                    )
                }
            )
            val prepared = ArrayList<Pair<DocBlock, List<Line>?>>()
            var totalH = 0f
            for (block in blocks) {
                when (block) {
                    is DocBlock.Para -> {
                        val para = subst(block.paragraph)
                        val (ds, db) = docxDefaults(para)
                        val lines = buildLines(para, contentWidth - effIndent(para), ds, db)
                        prepared.add(block to lines)
                        totalH += para.spaceBeforePt +
                            lines.sumOf { it.height.toDouble() }.toFloat() + para.spaceAfterPt
                    }
                    is DocBlock.Shape -> {
                        val lines = block.paragraphs.flatMap { para ->
                            val (ds, db) = docxDefaults(para)
                            buildLines(subst(para), contentWidth, ds, db)
                        }
                        prepared.add(block to lines)
                        totalH += lines.sumOf { it.height.toDouble() }.toFloat()
                    }
                    is DocBlock.Image -> {
                        prepared.add(block to null)
                        totalH += 40f
                    }
                    else -> prepared.add(block to null)
                }
            }
            return prepared to totalH
        }

        /** Typesets collected footnotes at the page foot with the usual separator rule. */
        private fun flushNotes() {
            val stream = cs ?: return
            if (pageNotes.isEmpty()) return
            var y = bottomLimit - notesHeight
            stream.setStrokingColor(0.6f, 0.6f, 0.6f)
            stream.setLineWidth(0.5f)
            stream.moveTo(model.marginLeftPt, model.pageHeightPt - (y - 7f))
            stream.lineTo(model.marginLeftPt + 130f, model.pageHeightPt - (y - 7f))
            stream.stroke()
            for (notePara in pageNotes) {
                for (line in buildLines(notePara, contentWidth, 8.5f, false)) {
                    renderLine(
                        stream, line,
                        leftX = model.marginLeftPt,
                        availWidth = contentWidth,
                        baselineFromBottom = model.pageHeightPt - (y + line.maxSize * 0.8f),
                        align = 0,
                        defaultColor = BLACK
                    )
                    y += line.height
                }
                y += 2f
            }
            pageNotes.clear()
            notesHeight = 0f
        }

        /** Widths reserved by an active floating image/shape on each side (0 once passed). */
        private fun activeFloatShift(): Pair<Float, Float> {
            if (floatBottom <= cursorTop + 0.01f || (floatLeftW == 0f && floatRightW == 0f)) {
                floatLeftW = 0f; floatRightW = 0f; floatBottom = 0f
                return 0f to 0f
            }
            return floatLeftW to floatRightW
        }

        private fun drawPara(para: DocParagraph) {
            cs ?: return
            val (defaultSize, defaultBold) = docxDefaults(para)
            if (para.runs.none { it.text.isNotBlank() }) {
                if (cursorTop + defaultSize * LEADING > bodyLimit && !atPageTop) newPage()
                cursorTop += defaultSize * LEADING
                return
            }
            val indent = effIndent(para)
            val effectivePara = para.copy(
                runs = para.runs.map { run ->
                    run.copy(
                        text = run.text
                            .replace("{PAGE}", pages.size.coerceAtLeast(1).toString())
                            .replace("{NUMPAGES}", "")
                    )
                }
            )
            val (floatL, floatR) = activeFloatShift()
            // Comment-range markers travel with the text ("reviewed [1]").
            val markedPara = if (para.commentIds.isEmpty()) effectivePara else effectivePara.copy(
                runs = effectivePara.runs + StyleRun(
                    text = para.commentIds.mapNotNull { commentNoById[it] }
                        .joinToString("") { " [$it]" },
                    italic = true,
                    sizePt = defaultSize * 0.8f,
                    colorHex = "595959"
                )
            )
            val lines = buildLines(
                markedPara,
                (contentWidth - indent - floatL - floatR).coerceAtLeast(24f),
                defaultSize, defaultBold
            )
            val spaceBefore = if (para.spaceBeforePt > 0f) para.spaceBeforePt
            else headingSpaceBefore(para.headingLevel)
            val firstHeight = lines.firstOrNull()?.height ?: 0f
            if (!atPageTop && cursorTop + spaceBefore + firstHeight > bodyLimit) {
                newPage()
            } else if (!atPageTop) {
                cursorTop += spaceBefore
            }
            val label = when {
                para.bullet -> "•"
                para.numbered -> {
                    val lvl = para.level.coerceIn(0, numberedCounters.lastIndex)
                    numberedCounters[lvl]++
                    for (d in (lvl + 1) until numberedCounters.size) numberedCounters[d] = 0
                    formatListNumber(numberedCounters[lvl], para.numFormat, para.numSuffix)
                }
                else -> null
            }
            if (!para.numbered) numberedCounters.fill(0)

            val lineLinks = ArrayList<PptxLink>()
            val bookmarkPage = pages.lastOrNull()
            if (bookmarkPage != null) {
                for (bm in para.bookmarks) {
                    bookmarkDests.putIfAbsent(
                        bm, bookmarkPage to (model.pageHeightPt - cursorTop)
                    )
                }
            }
            var recorded = false
            for ((index, line) in lines.withIndex()) {
                if (cursorTop + line.height > bodyLimit && !atPageTop) newPage()
                val s = cs ?: return
                if (para.headingLevel > 0 && !recorded) {
                    val level = when (para.headingLevel) {
                        9 -> 1
                        else -> para.headingLevel.coerceIn(1, 3)
                    }
                    outlineEntries.add(
                        OutlineEntry(
                            level = level,
                            title = para.plainText.trim().take(80),
                            page = pages.lastIndex,
                            yBottom = model.pageHeightPt - cursorTop
                        )
                    )
                    recorded = true
                }
                val baselineTop = cursorTop + line.maxSize * 0.8f
                renderLine(
                    s, line,
                    leftX = model.marginLeftPt + indent + floatL,
                    availWidth = contentWidth - indent - floatL - floatR,
                    baselineFromBottom = model.pageHeightPt - baselineTop,
                    align = para.align,
                    defaultColor = BLACK,
                    pageHeightPt = model.pageHeightPt,
                    linkSink = lineLinks
                )
                for (lnk in lineLinks) {
                    val linkPage = pages.lastOrNull() ?: continue
                    if (lnk.url.startsWith("#")) {
                        pendingInternalLinks.add(PendingLink(linkPage, lnk))
                    } else {
                        addLinkAnnotation(linkPage, model.pageHeightPt, lnk)
                    }
                }
                lineLinks.clear()
                if (index == 0 && label != null) {
                    drawLabel(
                        s, label,
                        rightEdgeX = model.marginLeftPt + indent + floatL - 6f,
                        baselineFromBottom = model.pageHeightPt - baselineTop,
                        size = defaultSize,
                        color = BLACK
                    )
                }
                cursorTop += line.height
            }
            // Footnotes are collected and typeset at the foot of the page (like Word).
            for (note in para.footnotes) {
                val notePara = DocParagraph(
                    runs = listOf(
                        StyleRun(
                            "${++nextNoteNo}. $note",
                            italic = true, sizePt = 8.5f, colorHex = "595959"
                        )
                    )
                )
                val noteLines = buildLines(notePara, contentWidth, 8.5f, false)
                pageNotes.add(notePara)
                notesHeight += noteLines.sumOf { it.height.toDouble() }.toFloat() + 2f
            }
            cursorTop += if (para.spaceAfterPt > 0f) para.spaceAfterPt
            else headingSpaceAfter(para.headingLevel)
        }

        private fun drawTable(table: DocBlock.Table) {
            val cols = table.rows.maxOfOrNull { row -> row.sumOf { it.gridSpan.coerceAtLeast(1) } } ?: 0
            if (cols == 0) return
            val weights = if (table.colWeights.size >= cols && table.colWeights.sum() > 0f) {
                table.colWeights
            } else {
                List(cols) { 1f }
            }
            val totalWeight = weights.sum().coerceAtLeast(0.001f)
            val colWidths = weights.map { contentWidth * it / totalWeight }

            class CellRender(
                val cell: DocTableCell,
                val x: Float,
                val w: Float,
                val lines: List<Line>,
                val imageHeights: List<Float>
            ) {
                val height: Float
                    get() = lines.sumOf { it.height.toDouble() }.toFloat() +
                        imageHeights.sum() +
                        if (imageHeights.isEmpty()) 0f else 4f
            }

            for (row in table.rows) {
                val renders = ArrayList<CellRender>()
                var col = 0
                for (cell in row) {
                    val span = cell.gridSpan.coerceAtLeast(1)
                    var cw = 0f
                    for (k in 0 until span) {
                        cw += colWidths.getOrElse(col + k) { contentWidth / cols }
                    }
                    var cellX = model.marginLeftPt
                    for (k in 0 until col) {
                        cellX += colWidths.getOrElse(k) { contentWidth / cols }
                    }
                    if (cell.covered) {
                        renders.add(CellRender(cell, cellX, cw, emptyList(), emptyList()))
                    } else {
                        val lines = cell.paragraphs.flatMap { para ->
                            val (ds, db) = docxDefaults(para)
                            buildLines(para, cw - 8f, ds, db)
                        }
                        val imgHs = cell.images.mapNotNull { img ->
                            val bytes = model.media[img.mediaPath] ?: return@mapNotNull null
                            val sz = intrinsicPtSize(bytes) ?: return@mapNotNull null
                            val tw = (img.widthPt ?: sz.first)
                                .coerceAtMost((cw - 8f).coerceAtLeast(10f))
                            val th = (tw * (sz.second / sz.first.coerceAtLeast(1f))).coerceAtMost(240f)
                            if (img.heightPt != null) minOf(th, img.heightPt) else th
                        }
                        renders.add(CellRender(cell, cellX, cw, lines, imgHs))
                    }
                    col += span
                }
                val rowHeight = ((renders.maxOfOrNull { it.height } ?: 0f) + 8f).coerceAtLeast(14f)
                if (cursorTop + rowHeight > bodyLimit && !atPageTop) newPage()
                val stream = cs ?: return
                val rowTop = cursorTop
                for (render in renders) {
                    if (render.cell.covered) continue
                    render.cell.fillHex?.let(::hexRgb)?.let { rgb ->
                        stream.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                        stream.addRect(
                            render.x,
                            model.pageHeightPt - (rowTop + rowHeight),
                            render.w, rowHeight
                        )
                        stream.fill()
                    }
                    val borderRgb = render.cell.borderHex?.let(::hexRgb)
                    if (borderRgb != null) {
                        stream.setStrokingColor(borderRgb[0], borderRgb[1], borderRgb[2])
                    } else {
                        stream.setStrokingColor(0.45f, 0.45f, 0.45f)
                    }
                    stream.setLineWidth(
                        if (render.cell.borderWidthPt > 0f) render.cell.borderWidthPt else 0.5f
                    )
                    stream.addRect(
                        render.x,
                        model.pageHeightPt - (rowTop + rowHeight),
                        render.w, rowHeight
                    )
                    stream.closePath()
                    stream.stroke()
                    var cy = rowTop + 4f
                    for (line in render.lines) {
                        val baselineTop = cy + line.maxSize * 0.8f
                        renderLine(
                            stream, line,
                            leftX = render.x + 4f,
                            availWidth = render.w - 8f,
                            baselineFromBottom = model.pageHeightPt - baselineTop,
                            align = 0,
                            defaultColor = BLACK
                        )
                        cy += line.height
                    }
                    render.cell.images.forEachIndexed { imgIdx, img ->
                        val bytes = model.media[img.mediaPath] ?: return@forEachIndexed
                        val sz = intrinsicPtSize(bytes) ?: return@forEachIndexed
                        val th = render.imageHeights.getOrElse(imgIdx) { 0f }
                        val tw = (img.widthPt ?: sz.first)
                            .coerceAtMost((render.w - 8f).coerceAtLeast(10f))
                        drawImage(
                            stream, document, bytes, img.mediaPath, imageCache,
                            render.x + 4f, cy, tw, th, model.pageHeightPt
                        )
                        cy += th + 4f
                    }
                }
                cursorTop = rowTop + rowHeight
            }
        }

        private fun drawImageBlock(block: DocBlock.Image) {
            val bytes = model.media[block.mediaPath] ?: return
            val size = intrinsicPtSize(bytes) ?: return
            val natW = block.widthPt ?: size.first
            val natH = block.heightPt ?: size.second
            val scale = minOf(
                contentWidth / natW.coerceAtLeast(1f),
                contentHeight.coerceAtLeast(1f) / natH.coerceAtLeast(1f),
                1f
            )
            var w = natW * scale
            var h = natH * scale
            if (block.floatSide != 0 && w > contentWidth * 0.6f) {
                h *= contentWidth * 0.6f / w
                w = contentWidth * 0.6f
            }
            if (cursorTop + h > bodyLimit && !atPageTop) newPage()
            val stream = cs ?: return
            if (block.floatSide != 0) {
                val fx = if (block.floatSide == 1) model.marginLeftPt
                else model.pageWidthPt - model.marginRightPt - w
                drawImagePlaced(
                    stream, document, bytes, block.mediaPath, imageCache,
                    fx, cursorTop, w, h, model.pageHeightPt,
                    cropL = block.cropL, cropT = block.cropT, cropR = block.cropR, cropB = block.cropB
                )
                if (block.floatSide == 1) floatLeftW = w + 10f else floatRightW = w + 10f
                floatBottom = cursorTop + h
                return
            }
            drawImage(
                stream, document, bytes, block.mediaPath, imageCache,
                x = model.marginLeftPt + (contentWidth - w) / 2f,
                yTop = cursorTop,
                w = w, h = h,
                pageHeight = model.pageHeightPt
            )
            cursorTop += h + 6f
        }

        private fun drawShapeBlock(block: DocBlock.Shape) {
            val w = (block.widthPt ?: contentWidth).coerceIn(20f, contentWidth)
            var h = block.heightPt
            if (h == null) {
                var est = 11.2f
                for (para in block.paragraphs) {
                    val (ds, db) = docxDefaults(para)
                    val lines = buildLines(
                        para, (w - 14.4f - effIndent(para)).coerceAtLeast(10f), ds, db
                    )
                    est += para.spaceBeforePt +
                        lines.sumOf { it.height.toDouble() }.toFloat() + para.spaceAfterPt
                }
                h = est.coerceIn(28f, contentHeight.coerceAtLeast(28f))
            }
            if (cursorTop + h > bodyLimit && !atPageTop) newPage()
            val stream = cs ?: return
            val floating = block.floatSide != 0
            val x = when {
                block.floatSide == 1 -> model.marginLeftPt
                block.floatSide == 2 -> model.pageWidthPt - model.marginRightPt - w
                else -> model.marginLeftPt + (contentWidth - w) / 2f
            }
            drawShapeFill(
                stream, document, model.media, imageCache,
                block.fill, block.lineHex, block.lineWidthPt,
                block.geometry, block.pathSegs,
                x, cursorTop, w, h, model.pageHeightPt,
                lineDash = block.lineDash,
                hasShadow = block.hasShadow
            )
            if (floating) {
                if (block.floatSide == 1) floatLeftW = w + 10f else floatRightW = w + 10f
                floatBottom = cursorTop + h
                drawParagraphsInRect(
                    stream, model.pageHeightPt, x, cursorTop, w, h,
                    block.paragraphs, BLACK
                ) { docxDefaults(it) }
                return
            }
            drawParagraphsInRect(
                stream, model.pageHeightPt, x, cursorTop, w, h,
                block.paragraphs, BLACK
            ) { docxDefaults(it) }
            cursorTop += h + 6f
        }

        private fun drawChartBlock(block: DocBlock.ChartBlock) {
            val w = (block.widthPt ?: contentWidth).coerceIn(20f, contentWidth)
            val h = (block.heightPt ?: (w * 0.62f)).coerceIn(20f, contentHeight.coerceAtLeast(20f))
            if (cursorTop + h > bodyLimit && !atPageTop) newPage()
            val stream = cs ?: return
            drawChart(
                stream, block.chart,
                model.marginLeftPt + (contentWidth - w) / 2f, cursorTop, w, h,
                model.pageHeightPt, BLACK
            )
            cursorTop += h + 6f
        }

        private fun drawDiagramBlock(block: DocBlock.DiagramBlock) {
            val w = (block.widthPt ?: contentWidth).coerceIn(20f, contentWidth)
            val estH = (block.items.size * 44f).coerceAtLeast(44f)
            val h = (block.heightPt ?: estH).coerceIn(20f, contentHeight.coerceAtLeast(20f))
            if (cursorTop + h > bodyLimit && !atPageTop) newPage()
            val stream = cs ?: return
            drawDiagram(
                stream,
                model.marginLeftPt + (contentWidth - w) / 2f, cursorTop, w, h,
                model.pageHeightPt, block.items
            )
            cursorTop += h + 6f
        }

        private fun drawPlaceholderBlock(block: DocBlock.Placeholder) {
            val w = (block.widthPt ?: contentWidth).coerceIn(20f, contentWidth)
            val h = (block.heightPt ?: 54f).coerceIn(20f, contentHeight.coerceAtLeast(20f))
            if (cursorTop + h > bodyLimit && !atPageTop) newPage()
            val stream = cs ?: return
            drawPlaceholderBox(
                stream,
                model.marginLeftPt + (contentWidth - w) / 2f, cursorTop, w, h,
                model.pageHeightPt, block.label
            )
            cursorTop += h + 6f
        }

        private fun buildOutline() {
            if (outlineEntries.isEmpty()) return
            runCatching {
                val outline = PDDocumentOutline()
                val stack = ArrayDeque<Pair<Int, PDOutlineItem>>()
                for (entry in outlineEntries) {
                    val page = pages.getOrNull(entry.page) ?: continue
                    val item = PDOutlineItem()
                    item.title = entry.title.ifBlank { "Section" }
                    val dest = PDPageXYZDestination()
                    dest.page = page
                    dest.left = model.marginLeftPt.toInt()
                    dest.top = entry.yBottom.toInt()
                    dest.zoom = -1f
                    item.destination = dest
                    if (entry.level == 1) runCatching { item.openNode() }
                    while (stack.isNotEmpty() && stack.last().first >= entry.level) {
                        stack.removeLast()
                    }
                    val parent = stack.lastOrNull()?.second
                    if (parent == null) outline.addLast(item) else parent.addLast(item)
                    stack.addLast(entry.level to item)
                }
                document.documentCatalog.documentOutline = outline
            }
        }
    }

    // ------------------------------------------------------------------ PPTX layout

    private fun pptxDefaults(para: DocParagraph): Pair<Float, Boolean> =
        if (para.headingLevel == 9) 32f to true else 18f to false

    private fun drawPptxTextBox(
        cs: PDPageContentStream,
        document: PDDocument,
        model: PptxModel,
        imageCache: MutableMap<String, PDImageXObject>,
        item: PptxItem.Text,
        defaultColor: FloatArray,
        slideNumber: Int = 1
    ): List<PptxLink> {
        // Footer placeholders inherited from master/layout carry this token for the
        // slide number; substitute the number of the slide being drawn.
        val paragraphs =
            if (item.paragraphs.any { para -> para.runs.any { "{SLIDENUM}" in it.text } }) {
                item.paragraphs.map { para ->
                    para.copy(runs = para.runs.map { run ->
                        if ("{SLIDENUM}" in run.text) {
                            run.copy(text = run.text.replace("{SLIDENUM}", slideNumber.toString()))
                        } else {
                            run
                        }
                    })
                }
            } else {
                item.paragraphs
            }

        // Rotated shapes and vertical text: lay the text out in the shape's own frame,
        // then rotate the whole frame about the shape centre (as PowerPoint does).
        // Screen-clockwise rotation is negative in PDF coordinates (y-axis points up).
        val vertDeg = when (item.vertText) {
            1 -> 90f
            2 -> -90f
            else -> 0f
        }
        val normRot = ((item.rotationDeg + vertDeg) % 360f + 360f) % 360f
        val doRotate = normRot > 0.01f && normRot < 359.99f
        val swapDims = item.vertText != 0
        val cxPt = item.xPt + item.wPt / 2f
        val cyTopPt = item.yPt + item.hPt / 2f
        val bx = if (swapDims) cxPt - item.hPt / 2f else item.xPt
        val by = if (swapDims) cyTopPt - item.wPt / 2f else item.yPt
        val bw = if (swapDims) item.hPt else item.wPt
        val bh = if (swapDims) item.wPt else item.hPt

        val runLinks = ArrayList<PptxLink>()
        if (doRotate) {
            cs.saveGraphicsState()
            val theta = Math.toRadians(-normRot.toDouble())
            val c = cos(theta).toFloat()
            val sn = sin(theta).toFloat()
            val cxB = cxPt
            val cyB = model.pageHeightPt - cyTopPt
            cs.transform(
                Matrix(c, sn, -sn, c, cxB - (c * cxB - sn * cyB), cyB - (sn * cxB + c * cyB))
            )
        }
        try {
            val availW = (bw - item.insetLeftPt - item.insetRightPt).coerceAtLeast(20f)
            val availH = (bh - item.insetTopPt * 2f).coerceAtLeast(10f)
            if (item.fill != null || item.lineHex != null || item.geometry != "rect" || item.pathSegs.isNotEmpty()) {
                drawShapeFill(
                    cs, document, model.media, imageCache,
                    item.fill, item.lineHex, item.lineWidthPt,
                    item.geometry, item.pathSegs,
                    bx, by, bw, bh, model.pageHeightPt,
                    0f, item.flipH, item.flipV, lineDash = item.lineDash,
                    hasShadow = item.hasShadow, adjs = item.adjs
                )
            }

            fun buildAll(scale: Float): List<List<Line>> = paragraphs.map { para ->
                val indent = effIndent(para)
                val (size, bold) = pptxDefaults(para)
                // wrap="none"/spAutoSize: PowerPoint doesn't wrap at the box width.
                val width = if (item.overflowText) 100000f else availW - indent
                buildLines(para, width, size, bold, scale)
            }

            fun totalHeight(all: List<List<Line>>): Float =
                paragraphs.zip(all).sumOf { (para, lines) ->
                    (para.spaceBeforePt + para.spaceAfterPt +
                        lines.sumOf { it.height.toDouble() }).toDouble()
                }.toFloat()

            var allLines = buildAll(1f)
            var total = totalHeight(allLines)
            if (!item.overflowText && total > availH && total > 0f) {
                // Shrink the whole box's type so the slide content stays on-slide
                val scale = (availH / total).coerceAtLeast(0.4f)
                allLines = buildAll(scale)
                total = totalHeight(allLines)
            }

            val anchorOffset = when (item.verticalAnchor) {
                1 -> ((availH - total) / 2f).coerceAtLeast(0f)
                2 -> (availH - total).coerceAtLeast(0f)
                else -> 0f
            }
            var cy = by + item.insetTopPt + anchorOffset
            var counter = 0
            for ((paraIndex, para) in paragraphs.withIndex()) {
                val lines = allLines.getOrElse(paraIndex) { emptyList() }
                val indent = effIndent(para)
                val (defaultSize, _) = pptxDefaults(para)
                val label = when {
                    para.bullet -> "\u2022"
                    para.numbered -> {
                        counter++
                        formatListNumber(counter, para.numFormat, para.numSuffix)
                    }
                    else -> null
                }
                if (!para.numbered) counter = 0
                cy += para.spaceBeforePt
                for ((lineIndex, line) in lines.withIndex()) {
                    val baselineTop = cy + line.maxSize * 0.8f
                    renderLine(
                        cs, line,
                        leftX = bx + item.insetLeftPt + indent,
                        availWidth = availW - indent,
                        baselineFromBottom = model.pageHeightPt - baselineTop,
                        align = para.align,
                        defaultColor = defaultColor
                    )
                    if (lineIndex == 0 && label != null) {
                        drawLabel(
                            cs, label,
                            rightEdgeX = bx + item.insetLeftPt + indent - 6f,
                            baselineFromBottom = model.pageHeightPt - baselineTop,
                            size = defaultSize,
                            color = defaultColor
                        )
                    }
                    // Clickable rectangles for hyperlink runs (unrotated boxes only:
                    // annotation rects are page-axis-aligned).
                    if (!doRotate) {
                        val lineAvail = availW - indent
                        val leftoverX = (lineAvail - line.width).coerceAtLeast(0f)
                        var txPen = bx + item.insetLeftPt + indent + when (para.align) {
                            1 -> leftoverX / 2f
                            2 -> leftoverX
                            else -> 0f
                        }
                        var justifyX = 0f
                        if (para.align == 3 && !line.lastInPara) {
                            var spacesX = 0
                            for (tokX in line.toks) {
                                if (tokX.space) spacesX++
                            }
                            if (spacesX > 0) justifyX = leftoverX / spacesX
                        }
                        for (tiX in line.toks.indices) {
                            val tokX = line.toks[tiX]
                            val urlX = tokX.run.linkUrl
                            if (urlX != null && !tokX.newline && tokX.text.isNotBlank()) {
                                runLinks.add(
                                    PptxLink(
                                        txPen, cy,
                                        line.widths[tiX].coerceAtLeast(1f),
                                        line.height.coerceAtLeast(1f),
                                        urlX
                                    )
                                )
                            }
                            txPen += line.widths[tiX] + if (tokX.space) justifyX else 0f
                        }
                    }
                    cy += line.height
                }
                cy += para.spaceAfterPt
            }
            return runLinks
        } finally {
            if (doRotate) cs.restoreGraphicsState()
        }
    }

    private fun drawPptxTable(
        cs: PDPageContentStream,
        document: PDDocument,
        model: PptxModel,
        item: PptxItem.Table,
        imageCache: MutableMap<String, PDImageXObject>,
        defaultColor: FloatArray,
        linkSink: MutableList<PptxLink>? = null
    ) {
        val cols = item.rows.maxOfOrNull { row -> row.sumOf { it.gridSpan.coerceAtLeast(1) } } ?: 0
        if (cols == 0) return
        val weights = if (item.colWidthsPt.size >= cols && item.colWidthsPt.sum() > 0f) {
            item.colWidthsPt
        } else {
            List(cols) { item.wPt / cols }
        }
        val totalWeight = weights.sum().coerceAtLeast(0.001f)
        val colWidths = weights.map { item.wPt * it / totalWeight }
        val colX = FloatArray(cols + 1)
        for (i in 0 until cols) {
            colX[i + 1] = colX[i] + colWidths.getOrElse(i) { item.wPt / cols }
        }

        class CellLayout(
            val cell: PptxTableCell,
            val xOff: Float,
            val w: Float,
            /** Wrapped lines per paragraph, kept with their paragraph for alignment/spacing. */
            val blocks: List<Pair<DocParagraph, List<Line>>>
        ) {
            fun textHeight(): Float {
                var h = 0f
                for ((para, lines) in blocks) {
                    h += para.spaceBeforePt.coerceAtLeast(0f)
                    for (line in lines) h += line.height
                    h += para.spaceAfterPt.coerceAtLeast(0f)
                }
                return h
            }

            fun neededHeight(): Float =
                textHeight() + cell.marginTopPt + cell.marginBottomPt
        }

        val rowLayouts = ArrayList<List<CellLayout>>()
        for (row in item.rows) {
            val layouts = ArrayList<CellLayout>()
            var col = 0
            for (cell in row) {
                val span = cell.gridSpan.coerceAtLeast(1)
                val fromCol = minOf(col, cols)
                val toCol = minOf(col + span, cols)
                val cw = (colX[toCol] - colX[fromCol]).coerceAtLeast(0f)
                val textWidth = (cw - cell.marginLeftPt - cell.marginRightPt).coerceAtLeast(1f)
                val blocks = if (cell.covered) {
                    emptyList()
                } else {
                    cell.paragraphs.map { para -> para to buildLines(para, textWidth, 12f, false) }
                }
                layouts.add(CellLayout(cell, colX[fromCol], cw, blocks))
                col += span
            }
            rowLayouts.add(layouts)
        }

        // Row heights: declared heights are minima. Ordinary cells grow their own
        // row; a vertically spanning cell grows the last row of its span when its
        // content needs more room than the spanned declared heights provide.
        val rowCount = item.rows.size
        val heights = FloatArray(rowCount) { item.rowHeightsPt.getOrElse(it) { 0f } }
        for ((r, layouts) in rowLayouts.withIndex()) {
            for (layout in layouts) {
                if (layout.cell.covered || layout.cell.rowSpan > 1) continue
                heights[r] = maxOf(heights[r], layout.neededHeight())
            }
        }
        for ((r, layouts) in rowLayouts.withIndex()) {
            for (layout in layouts) {
                if (layout.cell.covered || layout.cell.rowSpan <= 1) continue
                val last = minOf(r + layout.cell.rowSpan - 1, rowCount - 1)
                var spanH = 0f
                for (k in r..last) spanH += heights[k]
                val deficit = layout.neededHeight() - spanH
                if (deficit > 0f) heights[last] += deficit
            }
        }
        val rowY = FloatArray(rowCount + 1)
        for (r in 0 until rowCount) {
            heights[r] = heights[r].coerceAtLeast(14f)
            rowY[r + 1] = rowY[r] + heights[r]
        }

        for ((r, layouts) in rowLayouts.withIndex()) {
            for (layout in layouts) {
                val cell = layout.cell
                if (cell.covered) continue
                val lastRow = minOf(r + cell.rowSpan.coerceAtLeast(1) - 1, rowCount - 1)
                val x = item.xPt + layout.xOff
                val yTop = item.yPt + rowY[r]
                val w = layout.w
                val h = rowY[lastRow + 1] - rowY[r]
                when (val f = cell.fill) {
                    is PptxFill.Solid -> hexRgb(f.hex)?.let { rgb ->
                        cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                        cs.addRect(x, model.pageHeightPt - (yTop + h), w, h)
                        cs.fill()
                    }
                    is PptxFill.Gradient -> {
                        cs.saveGraphicsState()
                        cs.addRect(x, model.pageHeightPt - (yTop + h), w, h)
                        cs.clip()
                        drawGradientRect(
                            cs, f.stops, f.angleDeg, x, yTop, w, h,
                            model.pageHeightPt, f.radial
                        )
                        cs.restoreGraphicsState()
                    }
                    is PptxFill.Picture -> {
                        val bytes = model.media[f.mediaPath]
                        if (bytes != null && w > 0f && h > 0f) {
                            cs.saveGraphicsState()
                            cs.addRect(x, model.pageHeightPt - (yTop + h), w, h)
                            cs.clip()
                            drawImagePlaced(
                                cs, document, bytes, f.mediaPath, imageCache,
                                x, yTop, w, h, model.pageHeightPt
                            )
                            cs.restoreGraphicsState()
                        }
                    }
                    is PptxFill.Pattern -> fillPatternRect(
                        cs, f, x, yTop, w, h, model.pageHeightPt
                    )
                    null, PptxFill.None -> Unit
                }
                drawCellBorders(cs, cell.borders, x, yTop, w, h, model.pageHeightPt)
                val textH = layout.textHeight()
                var ty = yTop + cell.marginTopPt + when (cell.vAnchor) {
                    1 -> ((h - textH - cell.marginTopPt - cell.marginBottomPt) / 2f).coerceAtLeast(0f)
                    2 -> (h - textH - cell.marginTopPt - cell.marginBottomPt).coerceAtLeast(0f)
                    else -> 0f
                }
                val textLeft = x + cell.marginLeftPt
                val textWidth = (w - cell.marginLeftPt - cell.marginRightPt).coerceAtLeast(1f)
                for ((para, lines) in layout.blocks) {
                    ty += para.spaceBeforePt.coerceAtLeast(0f)
                    for (line in lines) {
                        val baselineTop = ty + line.maxSize * 0.8f
                        renderLine(
                            cs, line,
                            leftX = textLeft,
                            availWidth = textWidth,
                            baselineFromBottom = model.pageHeightPt - baselineTop,
                            align = para.align,
                            defaultColor = defaultColor,
                            pageHeightPt = model.pageHeightPt,
                            linkSink = linkSink
                        )
                        ty += line.height
                    }
                    ty += para.spaceAfterPt.coerceAtLeast(0f)
                }
            }
        }
    }

    /** Cell borders: the uniform hairline default, or the parsed per-edge styles when present. */
    private fun drawCellBorders(
        cs: PDPageContentStream,
        borders: TableBorders?,
        x: Float,
        yTop: Float,
        w: Float,
        h: Float,
        pageHeight: Float
    ) {
        if (borders == null) {
            cs.setStrokingColor(0.55f, 0.55f, 0.55f)
            cs.setLineWidth(0.5f)
            cs.addRect(x, pageHeight - (yTop + h), w, h)
            cs.closePath()
            cs.stroke()
            return
        }
        fun edge(border: TableCellBorder?, horizontal: Boolean, fixed: Float, from: Float, to: Float) {
            if (border?.none == true) return
            val rgb = border?.hex?.let(::hexRgb)
            when {
                rgb != null -> cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
                border != null -> cs.setStrokingColor(0.3f, 0.3f, 0.3f)
                else -> cs.setStrokingColor(0.55f, 0.55f, 0.55f)
            }
            cs.setLineWidth(border?.widthPt?.coerceIn(0.25f, 12f) ?: 0.5f)
            val dash = border?.dash.orEmpty()
            if (dash.isNotEmpty()) cs.setLineDashPattern(dash.toFloatArray(), 0f)
            if (horizontal) {
                cs.moveTo(from, fixed)
                cs.lineTo(to, fixed)
            } else {
                cs.moveTo(fixed, pageHeight - from)
                cs.lineTo(fixed, pageHeight - to)
            }
            cs.stroke()
            if (dash.isNotEmpty()) cs.setLineDashPattern(floatArrayOf(), 0f)
        }
        val topPdfY = pageHeight - yTop
        val bottomPdfY = topPdfY - h
        edge(borders.top, horizontal = true, fixed = topPdfY, from = x, to = x + w)
        edge(borders.bottom, horizontal = true, fixed = bottomPdfY, from = x, to = x + w)
        edge(borders.left, horizontal = false, fixed = x, from = yTop, to = yTop + h)
        edge(borders.right, horizontal = false, fixed = x + w, from = yTop, to = yTop + h)
    }

}
