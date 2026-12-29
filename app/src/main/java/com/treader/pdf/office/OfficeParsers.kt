package com.treader.pdf.office

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-JVM parsers turning DOCX/PPTX (OOXML zip packages) into the models in
 * [OfficeModels]. No Android APIs here: everything runs on plain streams/maps so
 * it is unit-testable. Media bytes are kept in a path→bytes map for the writer.
 */
object OfficeParsers {

    // ------------------------------------------------------------------ zip

    /** Reads a zip package into memory with size guards (docx/pptx are untrusted input). */
    fun readZip(input: InputStream): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory && total <= MAX_TOTAL_BYTES) {
                    val bytes = zip.readBytes()
                    if (bytes.size <= MAX_ENTRY_BYTES) {
                        total += bytes.size
                        out[name] = bytes
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return out
    }

    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 96 * 1024 * 1024

    // ------------------------------------------------------------------ XML helpers

    private fun parseXml(bytes: ByteArray): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isExpandEntityReferences = false
        }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    private fun Element.kids(local: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && n.localName == local) out.add(n)
        }
        return out
    }

    private fun Element.kid(local: String): Element? = kids(local).firstOrNull()

    private fun Element.descendants(local: String): List<Element> {
        val nl = getElementsByTagNameNS("*", local)
        return (0 until nl.length).mapNotNull { nl.item(it) as? Element }
    }

    private fun Element.descendant(local: String): Element? = descendants(local).firstOrNull()

    private fun Element.attr(name: String): String? =
        getAttribute(name).takeIf { it.isNotEmpty() }

    /** Concatenated text of all descendant [local] elements (w:t / a:t). */
    private fun Element.deepText(local: String): String =
        descendants(local).joinToString("") { it.textContent.orEmpty() }

    /** Resolves a relationship target against the source part's directory. */
    private fun resolvePath(baseDir: String, target: String): String {
        val combined = if (target.startsWith("/")) target.trimStart('/') else "$baseDir/$target"
        val parts = ArrayList<String>()
        for (seg in combined.split("/")) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    /** Relationship Id → Target from a .rels part. */
    private fun parseRels(bytes: ByteArray?): Map<String, String> {
        if (bytes == null) return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        val rels = LinkedHashMap<String, String>()
        for (rel in root.kids("Relationship")) {
            val id = rel.attr("Id") ?: continue
            val target = rel.attr("Target") ?: continue
            rels[id] = target
        }
        return rels
    }

    private fun hexToRgb(hex: String?): FloatArray? {
        if (hex == null || hex.length != 6) return null
        val v = hex.toIntOrNull(16) ?: return null
        return floatArrayOf(((v shr 16) and 0xFF) / 255f, ((v shr 8) and 0xFF) / 255f, (v and 0xFF) / 255f)
    }

    // ------------------------------------------------------------------ DOCX

    fun parseDocx(entries: Map<String, ByteArray>): DocxModel {
        val docBytes = entries["word/document.xml"] ?: error("word/document.xml missing")
        val document = parseXml(docBytes)
        val body = document.documentElement.descendants("body").firstOrNull() ?: error("w:body missing")
        val rels = parseRels(entries["word/_rels/document.xml.rels"])
        val styleNames = parseDocxStyles(entries["word/styles.xml"])
        val numbering = parseDocxNumbering(entries["word/numbering.xml"])

        var pageW = 612f
        var pageH = 792f
        var mL = 72f; var mR = 72f; var mT = 72f; var mB = 72f
        val blocks = ArrayList<DocBlock>()

        for (child in body.kidsAll()) {
            when (child.localName) {
                "p" -> appendDocxParagraph(child, rels, styleNames, numbering, blocks)
                "tbl" -> parseDocxTable(child)?.let(blocks::add)
                "sectPr" -> {
                    child.kid("pgSz")?.let {
                        it.attr("w:w")?.toFloatOrNull()?.let { v -> pageW = v / 20f }
                        it.attr("w:h")?.toFloatOrNull()?.let { v -> pageH = v / 20f }
                    }
                    child.kid("pgMar")?.let { mar ->
                        mar.attr("w:left")?.toFloatOrNull()?.let { mL = it / 20f }
                        mar.attr("w:right")?.toFloatOrNull()?.let { mR = it / 20f }
                        mar.attr("w:top")?.toFloatOrNull()?.let { mT = it / 20f }
                        mar.attr("w:bottom")?.toFloatOrNull()?.let { mB = it / 20f }
                    }
                }
            }
        }

        val media = entries.filterKeys { it.startsWith("word/media/") }
        return DocxModel(pageW, pageH, mL, mR, mT, mB, blocks, media)
    }

    private fun Element.kidsAll(): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element) out.add(n)
        }
        return out
    }

    private fun parseDocxStyles(bytes: ByteArray?): Map<String, String> {
        if (bytes == null) return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        val map = HashMap<String, String>()
        for (style in root.kids("style")) {
            val id = style.attr("w:styleId") ?: continue
            val name = style.kid("name")?.attr("w:val") ?: continue
            map[id] = name
        }
        return map
    }

    /** "(numId,ilvl)" → numFmt ("bullet", "decimal", …). */
    private fun parseDocxNumbering(bytes: ByteArray?): Map<Pair<String, String>, String> {
        if (bytes == null) return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        val abstractFmt = HashMap<Pair<String, String>, String>()
        for (abs in root.kids("abstractNum")) {
            val absId = abs.attr("w:abstractNumId") ?: continue
            for (lvl in abs.kids("lvl")) {
                val ilvl = lvl.attr("w:ilvl") ?: "0"
                val fmt = lvl.kid("numFmt")?.attr("w:val") ?: continue
                abstractFmt[absId to ilvl] = fmt
            }
        }
        val out = HashMap<Pair<String, String>, String>()
        for (num in root.kids("num")) {
            val numId = num.attr("w:numId") ?: continue
            val absId = num.kid("abstractNumId")?.attr("w:val") ?: continue
            for ((key, fmt) in abstractFmt) {
                if (key.first == absId) out[numId to key.second] = fmt
            }
        }
        return out
    }

    private fun appendDocxParagraph(
        p: Element,
        rels: Map<String, String>,
        styleNames: Map<String, String>,
        numbering: Map<Pair<String, String>, String>,
        out: MutableList<DocBlock>
    ) {
        val paragraph = parseDocxParagraph(p, styleNames, numbering) { relId ->
            rels[relId]?.let { resolvePath("word", it) }
        }
        for (segment in paragraph.segments) {
            when (segment) {
                is DocSegment.Text -> if (segment.paragraph.runs.isNotEmpty() || out.isEmpty()) {
                    out.add(DocBlock.Para(segment.paragraph))
                }
                is DocSegment.Image -> out.add(DocBlock.Image(segment.mediaPath))
                DocSegment.PageBreak -> out.add(DocBlock.PageBreak)
            }
        }
    }

    private sealed interface DocSegment {
        data class Text(val paragraph: DocParagraph) : DocSegment
        data class Image(val mediaPath: String) : DocSegment
        data object PageBreak : DocSegment
    }

    private class DocxParaResult(val segments: List<DocSegment>)

    private fun parseDocxParagraph(
        p: Element,
        styleNames: Map<String, String>,
        numbering: Map<Pair<String, String>, String>,
        resolveImage: (String) -> String?
    ): DocxParaResult {
        val pPr = p.kid("pPr")
        val styleId = pPr?.kid("pStyle")?.attr("w:val") ?: ""
        val styleName = styleNames[styleId].orEmpty()
        val outline = pPr?.kid("outlineLvl")?.attr("w:val")?.toIntOrNull()
        val heading = when {
            outline != null -> (outline + 1).coerceIn(1, 3)
            styleName.contains("heading 1", true) || styleId.equals("Heading1", true) -> 1
            styleName.contains("heading 2", true) || styleId.equals("Heading2", true) -> 2
            styleName.contains("heading 3", true) || styleId.equals("Heading3", true) -> 3
            styleName.forEach { }.let { styleName.contains("title", true) || styleId.equals("Title", true) } -> 9
            else -> 0
        }
        val align = when (pPr?.kid("jc")?.attr("w:val")) {
            "center" -> 1
            "right" -> 2
            "both" -> 3
            else -> 0
        }
        val spacing = pPr?.kid("spacing")
        val spaceBefore = spacing?.attr("w:before")?.toFloatOrNull()?.div(20f) ?: 0f
        val spaceAfter = spacing?.attr("w:after")?.toFloatOrNull()?.div(20f) ?: 0f
        val lineRule = spacing?.attr("w:lineRule")
        val lineSpacing = spacing?.attr("w:line")?.toFloatOrNull()?.let {
            if (lineRule == "atLeast" || lineRule == "exact") it / 20f / 12f else it / 240f
        } ?: 0f

        var bullet = false
        var numbered = false
        val numPr = pPr?.kid("numPr")
        if (numPr != null) {
            val numId = numPr.kid("numId")?.attr("w:val") ?: ""
            val ilvl = numPr.kid("ilvl")?.attr("w:val") ?: "0"
            val fmt = numbering[numId to ilvl]
            if (fmt == "bullet") bullet = true else numbered = true
        }
        if (styleId.contains("ListBullet", true) || styleName.contains("list bullet", true)) bullet = true

        // Walk the paragraph's inline content in order, splitting at images/page breaks.
        val segments = ArrayList<DocSegment>()
        var runs = ArrayList<StyleRun>()
        fun flush() {
            if (runs.isNotEmpty()) {
                segments.add(
                    DocSegment.Text(
                        DocParagraph(
                            runs = runs.toList(),
                            headingLevel = heading,
                            align = align,
                            spaceBeforePt = spaceBefore,
                            spaceAfterPt = spaceAfter,
                            lineSpacing = lineSpacing,
                            bullet = bullet,
                            numbered = numbered
                        )
                    )
                )
                runs = ArrayList()
            }
        }
        fun walkInline(container: Element) {
            for (child in container.kidsAll()) {
                when (child.localName) {
                    "r" -> {
                        val imageRel = child.descendants("blip").firstOrNull()?.attr("r:embed")
                            ?: child.descendants("imagedata").firstOrNull()?.attr("r:id")
                        if (imageRel != null) {
                            flush()
                            resolveImage(imageRel)?.let { segments.add(DocSegment.Image(it)) }
                            continue
                        }
                        parseDocxRun(child)?.let { parsed ->
                            when (parsed) {
                                is DocxRunParsed.Text -> runs.add(parsed.run)
                                DocxRunParsed.PageBreak -> {
                                    flush()
                                    segments.add(DocSegment.PageBreak)
                                }
                                DocxRunParsed.LineBreak -> runs.add(StyleRun("\n"))
                            }
                        }
                    }
                    "hyperlink" -> walkInline(child)
                    "drawing", "pict" -> {
                        val imageRel = child.descendants("blip").firstOrNull()?.attr("r:embed")
                            ?: child.descendants("imagedata").firstOrNull()?.attr("r:id")
                        if (imageRel != null) {
                            flush()
                            resolveImage(imageRel)?.let { segments.add(DocSegment.Image(it)) }
                        }
                    }
                    "bookmarkStart", "bookmarkEnd", "proofErr", "permStart", "permEnd" -> Unit
                }
            }
        }
        walkInline(p)
        flush()
        return DocxParaResult(segments)
    }

    private sealed interface DocxRunParsed {
        data class Text(val run: StyleRun) : DocxRunParsed
        data object PageBreak : DocxRunParsed
        data object LineBreak : DocxRunParsed
    }

    private fun parseDocxRun(r: Element): DocxRunParsed? {
        val rPr = r.kid("rPr")
        fun flagOff(name: String): Boolean {
            val el = rPr?.kid(name) ?: return false
            val v = el.attr("w:val") ?: return true
            return v == "0" || v.equals("false", true) || v.equals("off", true) || v.equals("none", true)
        }
        val bold = rPr?.kid("b") != null && !flagOff("b")
        val italic = rPr?.kid("i") != null && !flagOff("i")
        val sizePt = rPr?.kid("sz")?.attr("w:val")?.toFloatOrNull()?.div(2f) ?: 0f
        val colorAttr = rPr?.kid("color")?.attr("w:val")
        val color = colorAttr?.takeIf { it.length == 6 && hexToRgb(it) != null }
        val underline = rPr?.kid("u") != null

        val sb = StringBuilder()
        var pageBreak = false
        var lineBreak = false
        for (child in r.kidsAll()) {
            when (child.localName) {
                "t" -> sb.append(child.textContent.orEmpty())
                "tab" -> sb.append("\t")
                "cr" -> lineBreak = true
                "br" -> {
                    if (child.attr("w:type") == "page") pageBreak = true else lineBreak = true
                }
            }
        }
        if (pageBreak) return DocxRunParsed.PageBreak
        val text = sb.toString()
        if (text.isEmpty()) return if (lineBreak) DocxRunParsed.LineBreak else null
        val run = StyleRun(
            text = if (lineBreak) "$text\n" else text,
            bold = bold, italic = italic, sizePt = sizePt, colorHex = color, underline = underline
        )
        return DocxRunParsed.Text(run)
    }

    private fun parseDocxTable(tbl: Element): DocBlock.Table? {
        val weights = tbl.kid("tblGrid")?.kids("gridCol")
            ?.mapNotNull { it.attr("w:w")?.toFloatOrNull() } ?: emptyList()
        val rows = ArrayList<List<String>>()
        for (tr in tbl.kids("tr")) {
            val cells = ArrayList<String>()
            for (tc in tr.kids("tc")) {
                val texts = ArrayList<String>()
                for (p in tc.kids("p")) {
                    val t = p.descendants("t").joinToString("") { it.textContent.orEmpty() }
                    if (t.isNotBlank()) texts.add(t)
                }
                cells.add(texts.joinToString("\n"))
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        if (rows.isEmpty()) return null
        return DocBlock.Table(rows, weights)
    }

    // ------------------------------------------------------------------ PPTX

    fun parsePptx(entries: Map<String, ByteArray>): PptxModel {
        val presBytes = entries["ppt/presentation.xml"] ?: error("ppt/presentation.xml missing")
        val pres = parseXml(presBytes)
        val presRels = parseRels(entries["ppt/_rels/presentation.xml.rels"])

        var pageW = 720f // 10in default
        var pageH = 405f // 7.5in... corrected below from sldSz when present
        pres.documentElement.descendants("sldSz").firstOrNull()?.let { sz ->
            sz.attr("cx")?.toDoubleOrNull()?.let { pageW = (it / 12700.0).toFloat() }
            sz.attr("cy")?.toDoubleOrNull()?.let { pageH = (it / 12700.0).toFloat() }
        }

        val slidePaths = ArrayList<String>()
        val sldIdLst = pres.documentElement.descendants("sldIdLst").firstOrNull()
        sldIdLst?.kids("sld")?.forEach { sld ->
            val rid = sld.attr("r:id") ?: return@forEach
            val target = presRels[rid] ?: return@forEach
            slidePaths.add(resolvePath("ppt", target))
        }
        if (slidePaths.isEmpty()) {
            entries.keys
                .filter { Regex("ppt/slides/slide\\d+\\.xml").matches(it) }
                .sortedBy { slideNumberOf(it) }
                .forEach(slidePaths::add)
        }

        val media = entries.filterKeys { it.startsWith("ppt/media/") }
        val slides = slidePaths.mapIndexed { index, path ->
            parsePptxSlide(entries, path, index + 1, pageW, pageH)
        }
        return PptxModel(pageW, pageH, slides, media)
    }

    private fun slideNumberOf(path: String): Int =
        Regex("slide(\\d+)\\.xml").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun emuToPt(emu: Double): Float = (emu / 12700.0).toFloat()

    private data class RectPt(val x: Float, val y: Float, val w: Float, val h: Float)

    private fun xfrmRect(shape: Element): RectPt? {
        val xfrm = shape.descendants("xfrm").firstOrNull() ?: return null
        val off = xfrm.kid("off") ?: return null
        val ext = xfrm.kid("ext") ?: return null
        val x = off.attr("x")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        val y = off.attr("y")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        val w = ext.attr("cx")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        val h = ext.attr("cy")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        return RectPt(x, y, w, h)
    }

    private fun parsePptxSlide(
        entries: Map<String, ByteArray>,
        slidePath: String,
        slideNumber: Int,
        pageW: Float,
        pageH: Float
    ): PptxSlide {
        val bytes = entries[slidePath]
            ?: return PptxSlide(null, emptyList())
        val root = parseXml(bytes).documentElement
        val dir = slidePath.substringBeforeLast('/')
        val relsFile = slidePath.substringBeforeLast('/') + "/_rels/" +
            slidePath.substringAfterLast('/') + ".rels"
        val rels = parseRels(entries[relsFile])

        // Placeholder rectangles inherited from the slide layout, by "type|idx"
        val layoutRects = HashMap<String, RectPt>()
        val layoutRel = rels.values.firstOrNull { it.contains("slideLayout") }
        if (layoutRel != null) {
            val layoutPath = resolvePath(dir, layoutRel)
            val layoutRoot = entries[layoutPath]?.let { runCatching { parseXml(it).documentElement }.getOrNull() }
            layoutRoot?.descendants("sp")?.forEach { sp ->
                val ph = sp.descendant("ph") ?: return@forEach
                val rect = xfrmRect(sp) ?: return@forEach
                layoutRects[phKey(ph)] = rect
            }
        }

        val bgHex = root.descendants("bg").firstOrNull()
            ?.descendants("srgbClr")?.firstOrNull()?.attr("val")

        val items = ArrayList<PptxItem>()
        val spTree = root.descendants("spTree").firstOrNull()
        if (spTree != null) {
            appendPptxShapes(spTree, rels, slideNumber, layoutRects, items)
        }
        return PptxSlide(bgHex, items)
    }

    private fun phKey(ph: Element): String {
        val type = ph.attr("type") ?: "body"
        val idx = ph.attr("idx") ?: ""
        return "$type|$idx"
    }

    private fun appendPptxShapes(
        container: Element,
        rels: Map<String, String>,
        slideNumber: Int,
        layoutRects: Map<String, RectPt>,
        out: MutableList<PptxItem>,
        baseDir: String = "ppt/slides"
    ) {
        for (child in container.kidsAll()) {
            when (child.localName) {
                "sp" -> {
                    val txBody = child.kid("txBody") ?: continue
                    val rect = xfrmRect(child)
                        ?: child.descendant("ph")?.let { layoutRects[phKey(it)] }
                        ?: continue
                    parsePptxTextBox(child, txBody, rect, slideNumber)?.let(out::add)
                }
                "pic" -> {
                    val rect = xfrmRect(child) ?: continue
                    val embed = child.descendants("blip").firstOrNull()?.attr("r:embed") ?: continue
                    val target = rels[embed] ?: continue
                    out.add(PptxItem.Image(rect.x, rect.y, rect.w, rect.h, resolvePath(baseDir, target)))
                }
                "graphicFrame" -> {
                    val rect = xfrmRect(child) ?: continue
                    val tbl = child.descendant("tbl") ?: continue
                    val colWidths = tbl.kid("tblGrid")?.kids("gridCol")
                        ?.mapNotNull { it.attr("w")?.toDoubleOrNull()?.let(::emuToPt) } ?: emptyList()
                    val rows = ArrayList<List<String>>()
                    for (tr in tbl.kids("tr")) {
                        val cells = ArrayList<String>()
                        for (tc in tr.kids("tc")) {
                            val tx = tc.kid("txBody")
                            if (tx == null) {
                                cells.add("")
                                continue
                            }
                            cells.add(parsePptxParagraphs(tx, slideNumber).joinToString("\n") { it.plainText })
                        }
                        if (cells.isNotEmpty()) rows.add(cells)
                    }
                    if (rows.isNotEmpty()) out.add(PptxItem.Table(rect.x, rect.y, rect.w, rows, colWidths))
                }
                "grpSp" -> appendPptxShapes(child, rels, slideNumber, layoutRects, out, baseDir)
                else -> Unit // connectors/freeforms/shapes without text: skipped
            }
        }
    }

    private fun parsePptxTextBox(shape: Element, txBody: Element, rect: RectPt, slideNumber: Int): PptxItem.Text? {
        val bodyPr = txBody.kid("bodyPr")
        fun inset(name: String, defaultPt: Float): Float =
            bodyPr?.attr(name)?.toDoubleOrNull()?.let(::emuToPt) ?: defaultPt
        val anchor = when (bodyPr?.attr("anchor")) {
            "ctr" -> 1
            "b" -> 2
            else -> 0
        }
        val phType = shape.descendant("ph")?.attr("type")
        val headingLevel = if (phType == "title" || phType == "ctrTitle") 9 else 0
        val paragraphs = parsePptxParagraphs(txBody, slideNumber, headingLevel)
        if (paragraphs.isEmpty()) return null
        return PptxItem.Text(
            xPt = rect.x, yPt = rect.y, wPt = rect.w, hPt = rect.h,
            insetLeftPt = inset("lIns", 7.2f),
            insetRightPt = inset("rIns", 7.2f),
            insetTopPt = inset("tIns", 3.6f),
            verticalAnchor = anchor,
            paragraphs = paragraphs
        )
    }

    private fun parsePptxParagraphs(txBody: Element, slideNumber: Int, headingLevel: Int = 0): List<DocParagraph> {
        val out = ArrayList<DocParagraph>()
        for (p in txBody.kids("p")) {
            out.add(parsePptxParagraph(p, slideNumber, headingLevel))
        }
        return out.filter { it.runs.isNotEmpty() }
    }

    private fun parsePptxParagraph(p: Element, slideNumber: Int, headingLevel: Int = 0): DocParagraph {
        val pPr = p.kid("pPr")
        val align = when (pPr?.attr("algn")) {
            "ctr" -> 1
            "r" -> 2
            "just" -> 3
            else -> 0
        }
        val lineSpacing = pPr?.kid("lnSpc")?.kid("spcPct")?.attr("val")?.toFloatOrNull()?.let { it / 100000f } ?: 0f
        val bullet = pPr?.kid("buChar") != null
        val numbered = pPr?.kid("buAutoNum") != null
        val endSz = p.descendant("endParaRPr")?.attr("sz")?.toFloatOrNull()?.div(100f) ?: 0f

        val runs = ArrayList<StyleRun>()
        for (child in p.kidsAll()) {
            when (child.localName) {
                "r" -> {
                    val rPr = child.kid("rPr")
                    val text = child.kid("t")?.textContent.orEmpty()
                    if (text.isEmpty()) continue
                    val size = rPr?.attr("sz")?.toFloatOrNull()?.div(100f)?.takeIf { it > 0 } ?: endSz
                    val fill = rPr?.kid("solidFill")?.descendant("srgbClr")?.attr("val")
                    runs.add(
                        StyleRun(
                            text = text,
                            bold = rPr?.attr("b") == "1",
                            italic = rPr?.attr("i") == "1",
                            sizePt = size,
                            colorHex = fill?.takeIf { hexToRgb(it) != null }
                        )
                    )
                }
                "fld" -> {
                    val type = child.attr("type")
                    val placeholder = when (type) {
                        "slidenum" -> slideNumber.toString()
                        "datetime" -> ""
                        else -> child.kid("t")?.textContent.orEmpty()
                    }
                    if (placeholder.isNotEmpty()) runs.add(StyleRun(placeholder))
                }
                "br" -> runs.add(StyleRun("\n"))
            }
        }
        return DocParagraph(
            runs = runs,
            headingLevel = headingLevel,
            align = align,
            lineSpacing = lineSpacing,
            bullet = bullet,
            numbered = numbered
        )
    }
}
