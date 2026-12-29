package com.treader.pdf.office

import android.graphics.BitmapFactory
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem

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
        val pages = ArrayList<PDPage>()
        val imageCache = HashMap<String, PDImageXObject>()
        for (slide in model.slides) {
            val page = PDPage(PDRectangle(model.pageWidthPt, model.pageHeightPt))
            document.addPage(page)
            pages.add(page)
            val cs = PDPageContentStream(document, page)
            try {
                val bgRgb = slide.backgroundHex?.let(::hexRgb)
                if (bgRgb != null) {
                    cs.setNonStrokingColor(bgRgb[0], bgRgb[1], bgRgb[2])
                    cs.addRect(0f, 0f, model.pageWidthPt, model.pageHeightPt)
                    cs.fill()
                }
                val defaultColor =
                    if (bgRgb != null && luminance(bgRgb) < 0.4f) WHITE else BLACK
                for (item in slide.items) {
                    when (item) {
                        is PptxItem.Text -> drawPptxTextBox(cs, model, item, defaultColor)
                        is PptxItem.Image -> {
                            val bytes = model.media[item.mediaPath] ?: continue
                            val size = intrinsicPtSize(bytes) ?: continue
                            val scale = minOf(
                                item.wPt / size.first.coerceAtLeast(1f),
                                item.hPt / size.second.coerceAtLeast(1f)
                            )
                            val w = size.first * scale
                            val h = size.second * scale
                            drawImage(
                                cs, document, bytes, item.mediaPath, imageCache,
                                item.xPt + (item.wPt - w) / 2f,
                                item.yPt + (item.hPt - h) / 2f,
                                w, h, model.pageHeightPt
                            )
                        }
                        is PptxItem.Table -> drawPptxTable(cs, model, item, defaultColor)
                    }
                }
            } finally {
                cs.close()
            }
        }
        if (pages.isEmpty()) {
            document.addPage(PDPage(PDRectangle(model.pageWidthPt, model.pageHeightPt)))
        }
    }

    // ------------------------------------------------------------------ shared types

    private data class Tok(
        val text: String,
        val run: StyleRun,
        val size: Float,
        val bold: Boolean,
        val newline: Boolean = false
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

    private fun fontFor(bold: Boolean, italic: Boolean): PDType1Font = when {
        bold && italic -> PDType1Font.HELVETICA_BOLD_OBLIQUE
        bold -> PDType1Font.HELVETICA_BOLD
        italic -> PDType1Font.HELVETICA_OBLIQUE
        else -> PDType1Font.HELVETICA
    }

    private fun measureText(text: String, font: PDType1Font, size: Float): Float =
        try {
            font.getStringWidth(text) / 1000f * size
        } catch (_: Exception) {
            text.length * size * 0.5f
        }

    private fun tokWidth(tok: Tok): Float =
        if (tok.newline || tok.text.isEmpty()) 0f
        else measureText(tok.text, fontFor(tok.bold, tok.run.italic), tok.size)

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
                    v == "\n" -> out.add(Tok("", run, size, bold, newline = true))
                    v.isBlank() -> out.add(Tok(v, run, size, bold))
                    else -> out.add(Tok(v, run, size, bold))
                }
            }
        }
        return out
    }

    private fun splitLongWord(tok: Tok, availWidth: Float): List<Tok> {
        val chunks = ArrayList<Tok>()
        var remaining = tok.text
        while (remaining.length > 1 && tokWidth(tok.copy(text = remaining)) > availWidth) {
            var cut = remaining.length
            while (cut > 1 && tokWidth(tok.copy(text = remaining.substring(0, cut))) > availWidth) cut--
            chunks.add(tok.copy(text = remaining.substring(0, cut)))
            remaining = remaining.substring(cut)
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
        defaultColor: FloatArray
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

        cs.beginText()
        cs.newLineAtOffset(startX, baselineFromBottom)
        var first = true
        var prevAdvance = 0f
        var curFont: PDType1Font? = null
        var curSize = -1f
        var curColorKey: String? = null
        for (i in line.toks.indices) {
            val tok = line.toks[i]
            if (tok.newline || tok.text.isEmpty()) continue
            val advance = line.widths[i] + if (tok.space) justifyExtra else 0f
            if (!first) cs.newLineAtOffset(prevAdvance, 0f)
            first = false
            val font = fontFor(tok.bold, tok.run.italic)
            if (font !== curFont || tok.size != curSize) {
                cs.setFont(font, tok.size)
                curFont = font
                curSize = tok.size
            }
            val colorKey = tok.run.colorHex ?: ""
            if (colorKey != curColorKey) {
                val rgb = resolveColor(tok.run, defaultColor)
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                curColorKey = colorKey
            }
            cs.showText(tok.text)
            prevAdvance = advance
        }
        cs.endText()

        // Underlines, drawn as rules just below the baseline
        var x = startX
        for (i in line.toks.indices) {
            val tok = line.toks[i]
            val advance = if (tok.newline) 0f else line.widths[i] + if (tok.space) justifyExtra else 0f
            if (tok.run.underline && !tok.newline && !tok.space && tok.text.isNotEmpty()) {
                val rgb = resolveColor(tok.run, defaultColor)
                cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.setLineWidth((tok.size * 0.07f).coerceAtLeast(0.5f))
                val y = baselineFromBottom - tok.size * 0.14f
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
        val w = measureText(label, font, size)
        cs.beginText()
        cs.setFont(font, size)
        cs.setNonStrokingColor(color[0], color[1], color[2])
        cs.newLineAtOffset(rightEdgeX - w, baselineFromBottom)
        cs.showText(label)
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
            PDImageXObject.createFromByteArray(document, bytes, cacheKey)
        } catch (_: Exception) {
            return // unsupported format (e.g. EMF/WMF) — skip rather than fail conversion
        }
        if (cached == null) cache[cacheKey] = image
        cs.drawImage(image, x, pageHeight - (yTop + h), w, h)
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
        private var numberedCounter = 0

        private val bottomLimit get() = model.pageHeightPt - model.marginBottomPt
        private val contentWidth get() = model.pageWidthPt - model.marginLeftPt - model.marginRightPt
        private val contentHeight get() = bottomLimit - model.marginTopPt
        private val atPageTop get() = cursorTop <= model.marginTopPt + 0.01f

        fun write() {
            ensurePage()
            for (block in model.blocks) {
                when (block) {
                    is DocBlock.Para -> drawPara(block.paragraph)
                    is DocBlock.Table -> drawTable(block)
                    is DocBlock.Image -> drawImageBlock(block)
                    DocBlock.PageBreak -> newPage()
                }
            }
            finish()
            buildOutline()
        }

        private fun newPage() {
            cs?.close()
            val page = PDPage(PDRectangle(model.pageWidthPt, model.pageHeightPt))
            document.addPage(page)
            pages.add(page)
            cs = PDPageContentStream(document, page)
            cursorTop = model.marginTopPt
        }

        private fun ensurePage() {
            if (pages.isEmpty()) newPage()
        }

        private fun finish() {
            ensurePage()
            cs?.close()
            cs = null
        }

        private fun drawPara(para: DocParagraph) {
            cs ?: return
            val (defaultSize, defaultBold) = docxDefaults(para)
            if (para.runs.none { it.text.isNotBlank() }) {
                if (cursorTop + defaultSize * LEADING > bottomLimit && !atPageTop) newPage()
                cursorTop += defaultSize * LEADING
                return
            }
            val indent = if (para.bullet || para.numbered) 18f else 0f
            val lines = buildLines(para, contentWidth - indent, defaultSize, defaultBold)
            val spaceBefore = if (para.spaceBeforePt > 0f) para.spaceBeforePt
            else headingSpaceBefore(para.headingLevel)
            val firstHeight = lines.firstOrNull()?.height ?: 0f
            if (!atPageTop && cursorTop + spaceBefore + firstHeight > bottomLimit) {
                newPage()
            } else if (!atPageTop) {
                cursorTop += spaceBefore
            }
            val label = when {
                para.bullet -> "•"
                para.numbered -> {
                    numberedCounter++
                    "$numberedCounter."
                }
                else -> null
            }
            if (!para.numbered) numberedCounter = 0

            var recorded = false
            for ((index, line) in lines.withIndex()) {
                if (cursorTop + line.height > bottomLimit && !atPageTop) newPage()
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
                    leftX = model.marginLeftPt + indent,
                    availWidth = contentWidth - indent,
                    baselineFromBottom = model.pageHeightPt - baselineTop,
                    align = para.align,
                    defaultColor = BLACK
                )
                if (index == 0 && label != null) {
                    drawLabel(
                        s, label,
                        rightEdgeX = model.marginLeftPt + indent - 6f,
                        baselineFromBottom = model.pageHeightPt - baselineTop,
                        size = defaultSize,
                        color = BLACK
                    )
                }
                cursorTop += line.height
            }
            cursorTop += if (para.spaceAfterPt > 0f) para.spaceAfterPt
            else headingSpaceAfter(para.headingLevel)
        }

        private fun drawTable(table: DocBlock.Table) {
            val cols = table.rows.maxOfOrNull { it.size } ?: 0
            if (cols == 0) return
            val weights = if (table.colWeights.size == cols && table.colWeights.sum() > 0f) {
                table.colWeights
            } else {
                List(cols) { 1f }
            }
            val totalWeight = weights.sum().coerceAtLeast(0.001f)
            val colWidths = weights.map { contentWidth * it / totalWeight }

            for (row in table.rows) {
                val cellLines: List<List<Line>> = row.mapIndexed { ci, cellText ->
                    val cw = colWidths.getOrElse(ci) { contentWidth / cols }
                    cellText.split("\n").flatMap { segment ->
                        buildLines(
                            DocParagraph(runs = listOf(StyleRun(segment))),
                            cw - 8f, 10f, false
                        )
                    }
                }
                val tallest = cellLines.maxOfOrNull { lines ->
                    lines.sumOf { it.height.toDouble() }
                } ?: 0.0
                val rowHeight = tallest.toFloat() + 8f
                if (cursorTop + rowHeight > bottomLimit && !atPageTop) newPage()
                val s = cs ?: return
                val rowTop = cursorTop
                var x = model.marginLeftPt
                for (ci in 0 until cols) {
                    val cw = colWidths[ci]
                    s.setStrokingColor(0.45f, 0.45f, 0.45f)
                    s.setLineWidth(0.5f)
                    s.addRect(x, model.pageHeightPt - (rowTop + rowHeight), cw, rowHeight)
                    s.closePath()
                    s.stroke()
                    var cy = rowTop + 4f
                    for (line in cellLines.getOrElse(ci) { emptyList() }) {
                        val baselineTop = cy + line.maxSize * 0.8f
                        renderLine(
                            s, line,
                            leftX = x + 4f,
                            availWidth = cw - 8f,
                            baselineFromBottom = model.pageHeightPt - baselineTop,
                            align = 0,
                            defaultColor = BLACK
                        )
                        cy += line.height
                    }
                    x += cw
                }
                cursorTop = rowTop + rowHeight
            }
        }

        private fun drawImageBlock(block: DocBlock.Image) {
            val bytes = model.media[block.mediaPath] ?: return
            val size = intrinsicPtSize(bytes) ?: return
            val scale = minOf(
                contentWidth / size.first.coerceAtLeast(1f),
                contentHeight.coerceAtLeast(1f) / size.second.coerceAtLeast(1f),
                1f
            )
            val w = size.first * scale
            val h = size.second * scale
            if (cursorTop + h > bottomLimit && !atPageTop) newPage()
            val s = cs ?: return
            drawImage(
                s, document, bytes, block.mediaPath, imageCache,
                x = model.marginLeftPt + (contentWidth - w) / 2f,
                yTop = cursorTop,
                w = w, h = h,
                pageHeight = model.pageHeightPt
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
        model: PptxModel,
        item: PptxItem.Text,
        defaultColor: FloatArray
    ) {
        val availW = (item.wPt - item.insetLeftPt - item.insetRightPt).coerceAtLeast(20f)
        val availH = (item.hPt - item.insetTopPt * 2f).coerceAtLeast(10f)

        fun buildAll(scale: Float): List<List<Line>> = item.paragraphs.map { para ->
            val indent = if (para.bullet || para.numbered) 18f else 0f
            val (size, bold) = pptxDefaults(para)
            buildLines(para, availW - indent, size, bold, scale)
        }

        fun totalHeight(all: List<List<Line>>): Float =
            item.paragraphs.zip(all).sumOf { (para, lines) ->
                (para.spaceBeforePt + para.spaceAfterPt +
                    lines.sumOf { it.height.toDouble() }).toDouble()
            }.toFloat()

        var allLines = buildAll(1f)
        var total = totalHeight(allLines)
        if (total > availH && total > 0f) {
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
        var cy = item.yPt + item.insetTopPt + anchorOffset
        var counter = 0
        for ((paraIndex, para) in item.paragraphs.withIndex()) {
            val lines = allLines.getOrElse(paraIndex) { emptyList() }
            val indent = if (para.bullet || para.numbered) 18f else 0f
            val (defaultSize, _) = pptxDefaults(para)
            val label = when {
                para.bullet -> "•"
                para.numbered -> {
                    counter++
                    "$counter."
                }
                else -> null
            }
            if (!para.numbered) counter = 0
            cy += para.spaceBeforePt
            for ((lineIndex, line) in lines.withIndex()) {
                val baselineTop = cy + line.maxSize * 0.8f
                renderLine(
                    cs, line,
                    leftX = item.xPt + item.insetLeftPt + indent,
                    availWidth = availW - indent,
                    baselineFromBottom = model.pageHeightPt - baselineTop,
                    align = para.align,
                    defaultColor = defaultColor
                )
                if (lineIndex == 0 && label != null) {
                    drawLabel(
                        cs, label,
                        rightEdgeX = item.xPt + item.insetLeftPt + indent - 6f,
                        baselineFromBottom = model.pageHeightPt - baselineTop,
                        size = defaultSize,
                        color = defaultColor
                    )
                }
                cy += line.height
            }
            cy += para.spaceAfterPt
        }
    }

    private fun drawPptxTable(
        cs: PDPageContentStream,
        model: PptxModel,
        item: PptxItem.Table,
        defaultColor: FloatArray
    ) {
        val cols = item.rows.maxOfOrNull { it.size } ?: 0
        if (cols == 0) return
        val weights = if (item.colWidthsPt.size == cols && item.colWidthsPt.sum() > 0f) {
            item.colWidthsPt
        } else {
            List(cols) { item.wPt / cols }
        }
        val totalWeight = weights.sum().coerceAtLeast(0.001f)
        val colWidths = weights.map { item.wPt * it / totalWeight }

        var cy = item.yPt
        for (row in item.rows) {
            val cellLines: List<List<Line>> = row.mapIndexed { ci, cellText ->
                val cw = colWidths.getOrElse(ci) { item.wPt / cols }
                cellText.split("\n").flatMap { segment ->
                    buildLines(
                        DocParagraph(runs = listOf(StyleRun(segment))),
                        cw - 8f, 12f, false
                    )
                }
            }
            val tallest = cellLines.maxOfOrNull { lines -> lines.sumOf { it.height.toDouble() } } ?: 0.0
            val rowHeight = tallest.toFloat() + 8f
            var x = item.xPt
            for (ci in 0 until cols) {
                val cw = colWidths[ci]
                cs.setStrokingColor(0.55f, 0.55f, 0.55f)
                cs.setLineWidth(0.5f)
                cs.addRect(x, model.pageHeightPt - (cy + rowHeight), cw, rowHeight)
                cs.closePath()
                cs.stroke()
                var ty = cy + 4f
                for (line in cellLines.getOrElse(ci) { emptyList() }) {
                    val baselineTop = ty + line.maxSize * 0.8f
                    renderLine(
                        cs, line,
                        leftX = x + 4f,
                        availWidth = cw - 8f,
                        baselineFromBottom = model.pageHeightPt - baselineTop,
                        align = 0,
                        defaultColor = defaultColor
                    )
                    ty += line.height
                }
                x += cw
            }
            cy += rowHeight
        }
    }
}
