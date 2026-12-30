package com.treader.pdf.office

/** Parsed Office (OOXML) document models shared by the DOCX/PPTX parsers and the PDF writer. */

enum class OfficeKind { DOCX, PPTX }

data class StyleRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    /** Point size; 0 means "use the paragraph/document default". */
    val sizePt: Float = 0f,
    /** RRGGBB hex or null for automatic (black). */
    val colorHex: String? = null,
    val underline: Boolean = false,
    val strike: Boolean = false,
    /** "serif" / "mono" / null for sans (mapped to the nearest PDF standard font). */
    val fontFamily: String? = null,
    /** Extra character tracking in points (DrawingML spc / Word spacing). */
    val charSpacingPt: Float = 0f,
    /** External hyperlink target (a:hlinkClick), if this run is a link. */
    val linkUrl: String? = null,
    /** Text has an outer-shadow effect (WordArt/text effect); rendered as a grey offset copy. */
    val shadow: Boolean = false
)

data class DocParagraph(
    val runs: List<StyleRun>,
    /** 0 = body text, 1..3 = heading levels, 9 = title. */
    val headingLevel: Int = 0,
    /** 0 left, 1 centre, 2 right, 3 justify. */
    val align: Int = 0,
    val spaceBeforePt: Float = 0f,
    val spaceAfterPt: Float = 0f,
    /** Line-spacing multiplier; 0 = single (font-default leading). */
    val lineSpacing: Float = 0f,
    val bullet: Boolean = false,
    val numbered: Boolean = false,
    /** List level (0-based) when known. */
    val level: Int = 0,
    /** Explicit left indent from paragraph properties (pt); 0 = writer default. */
    val leftIndentPt: Float = 0f,
    /** Footnote/endnote texts attached to this paragraph, in order. */
    val footnotes: List<String> = emptyList(),
    /** Numbering format ("decimal", "lowerLetter", "upperRoman", …); null for non-lists. */
    val numFormat: String? = null,
    /** Suffix after the number ("." or ")"). */
    val numSuffix: String = ".",
    /** DOCX comment ids whose ranges overlap this paragraph, in order. */
    val commentIds: List<String> = emptyList(),
    /** Bookmark names (w:bookmarkStart) beginning in this paragraph (link destinations). */
    val bookmarks: List<String> = emptyList()
) {
    val plainText: String get() = runs.joinToString("") { it.text }
}

/** A Word reviewer comment (word/comments.xml), anchored by ranges in the body. */
data class DocComment(
    val id: String,
    val author: String = "",
    val date: String = "",
    val text: String
)

/** A vector path segment in normalized 0..1 shape coordinates (top-left origin). */
sealed interface PathSeg {
    data class MoveTo(val x: Float, val y: Float) : PathSeg
    data class LineTo(val x: Float, val y: Float) : PathSeg
    data class CurveTo(
        val x1: Float, val y1: Float,
        val x2: Float, val y2: Float,
        val x: Float, val y: Float
    ) : PathSeg

    data object Close : PathSeg
}

/** Shape/background fill. */
sealed interface PptxFill {
    data class Solid(val hex: String) : PptxFill
    /** Stops are (position 0..1, RRGGBB hex); angle in degrees (0 = left→right, 90 = top→bottom). */
    data class Gradient(
        val stops: List<Pair<Float, String>>,
        val angleDeg: Float = 0f,
        /** True for radial/path gradients (centre = first stop), false for linear. */
        val radial: Boolean = false
    ) : PptxFill

    /** Pattern fill: [hex] is the foreground colour, [bgHex] the background, [preset] the a:pattFill preset. */
    data class Pattern(val hex: String, val bgHex: String, val preset: String = "") : PptxFill
    data class Picture(val mediaPath: String) : PptxFill
    data object None : PptxFill
}

enum class ChartType { COLUMN, BAR, LINE, AREA, PIE, DOUGHNUT, SCATTER }

data class ChartSeries(
    val name: String = "",
    val values: List<Double> = emptyList(),
    val categories: List<String> = emptyList(),
    val xs: List<Double> = emptyList(),
    val colorHex: String? = null
)

data class OfficeChart(
    val type: ChartType = ChartType.COLUMN,
    val title: String? = null,
    val categories: List<String> = emptyList(),
    val series: List<ChartSeries> = emptyList()
)

data class DocTableCell(
    val paragraphs: List<DocParagraph> = emptyList(),
    val images: List<DocBlock.Image> = emptyList(),
    val fillHex: String? = null,
    val gridSpan: Int = 1,
    /** True for vertical-merge continuation cells (drawn as blank covered cells). */
    val covered: Boolean = false,
    /** Uniform cell border colour/width from tcBorders/tblBorders; null/0 = writer default. */
    val borderHex: String? = null,
    val borderWidthPt: Float = 0f
) {
    val plainText: String get() = paragraphs.joinToString("\n") { it.plainText }
}

sealed interface DocBlock {
    data class Para(val paragraph: DocParagraph) : DocBlock
    data class Table(val rows: List<List<DocTableCell>>, val colWeights: List<Float> = emptyList()) : DocBlock
    data class Image(
        val mediaPath: String,
        /** Display size from the document (pt); null = intrinsic/image size. */
        val widthPt: Float? = null,
        val heightPt: Float? = null,
        /** Source crop fractions (srcRect): amount cropped from each edge, 0..1. */
        val cropL: Float = 0f,
        val cropT: Float = 0f,
        val cropR: Float = 0f,
        val cropB: Float = 0f,
        /** Anchored floating image: 0 = in-flow block, 1 = float left, 2 = float right. */
        val floatSide: Int = 0
    ) : DocBlock

    /** A drawingML/VML shape or text box rendered in flow. */
    data class Shape(
        val widthPt: Float? = null,
        val heightPt: Float? = null,
        val geometry: String = "rect",
        val pathSegs: List<PathSeg> = emptyList(),
        val fill: PptxFill? = null,
        val lineHex: String? = null,
        val lineWidthPt: Float = 0f,
        val paragraphs: List<DocParagraph> = emptyList(),
        val lineDash: List<Float> = emptyList(),
        /** Anchored floating shape: 0 = in-flow block, 1 = float left, 2 = float right. */
        val floatSide: Int = 0,
        /** Shape carries an outer-shadow effect (a:effectLst/a:outerShdw). */
        val hasShadow: Boolean = false
    ) : DocBlock

    data class ChartBlock(
        val chart: OfficeChart,
        val widthPt: Float? = null,
        val heightPt: Float? = null
    ) : DocBlock

    data class DiagramBlock(
        val items: List<String>,
        val widthPt: Float? = null,
        val heightPt: Float? = null
    ) : DocBlock

    /** Unsupported embedded content (OLE object, video…) shown as a labelled frame. */
    data class Placeholder(
        val label: String,
        val widthPt: Float? = null,
        val heightPt: Float? = null
    ) : DocBlock

    data object PageBreak : DocBlock
}

data class DocxModel(
    val pageWidthPt: Float,
    val pageHeightPt: Float,
    val marginLeftPt: Float,
    val marginRightPt: Float,
    val marginTopPt: Float,
    val marginBottomPt: Float,
    val blocks: List<DocBlock>,
    val media: Map<String, ByteArray>,
    val headerBlocks: List<DocBlock> = emptyList(),
    val footerBlocks: List<DocBlock> = emptyList(),
    val headerDistancePt: Float = 36f,
    val footerDistancePt: Float = 36f,
    /** Different-first-page header/footer (w:type="first" references under titlePg). */
    val firstHeaderBlocks: List<DocBlock> = emptyList(),
    val firstFooterBlocks: List<DocBlock> = emptyList(),
    /** Reviewer comments; rendered as a "Comments" appendix (Word's print behaviour). */
    val comments: List<DocComment> = emptyList(),
    /** w:background colour (RRGGBB) painted behind every page, if the document sets one. */
    val backgroundHex: String? = null
)

sealed interface PptxItem {
    data class Text(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val insetLeftPt: Float, val insetRightPt: Float, val insetTopPt: Float,
        /** 0 top, 1 middle, 2 bottom. */
        val verticalAnchor: Int,
        val paragraphs: List<DocParagraph>,
        val fill: PptxFill? = null,
        val lineHex: String? = null,
        val lineWidthPt: Float = 0f,
        /** Preset geometry ("rect", "roundRect", "ellipse", "line", …) or custom path below. */
        val geometry: String = "rect",
        val pathSegs: List<PathSeg> = emptyList(),
        val rotationDeg: Float = 0f,
        val flipH: Boolean = false,
        val flipV: Boolean = false,
        val lineDash: List<Float> = emptyList(),
        /** wrap="none" or spAutoSize: PowerPoint lets this text overflow the box unshrunk. */
        val overflowText: Boolean = false,
        /** Shape carries an outer-shadow effect (a:effectLst/a:outerShdw). */
        val hasShadow: Boolean = false,
        /** Vertical text direction (bodyPr vert): 0 = horizontal, 1 = top-to-bottom, 2 = bottom-to-top. */
        val vertText: Int = 0,
        /** Preset-geometry adjustments from the shape's avLst: guide name to raw value as written. */
        val adjs: Map<String, Float> = emptyMap()
    ) : PptxItem

    data class Image(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val mediaPath: String,
        val rotationDeg: Float = 0f,
        val flipH: Boolean = false,
        val flipV: Boolean = false,
        /** Source crop fractions (a:srcRect): amount cropped from each edge, 0..1. */
        val cropL: Float = 0f,
        val cropT: Float = 0f,
        val cropR: Float = 0f,
        val cropB: Float = 0f
    ) : PptxItem

    data class Table(
        val xPt: Float, val yPt: Float, val wPt: Float,
        val rows: List<List<PptxTableCell>>,
        val colWidthsPt: List<Float>,
        val rowHeightsPt: List<Float> = emptyList()
    ) : PptxItem

    data class Chart(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val chart: OfficeChart
    ) : PptxItem

    data class Diagram(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val items: List<String>
    ) : PptxItem

    /** Unsupported embedded content (OLE object, video…) shown as a labelled frame. */
    data class Placeholder(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val label: String
    ) : PptxItem
}

data class PptxTableCell(
    val paragraphs: List<DocParagraph> = emptyList(),
    /** Explicit tcPr fill (solid/gradient/picture/pattern/none); null = table-style default. */
    val fill: PptxFill? = null,
    val gridSpan: Int = 1,
    val rowSpan: Int = 1,
    val covered: Boolean = false,
    /** Vertical text anchor from tcPr: 0 top, 1 middle, 2 bottom. */
    val vAnchor: Int = 0,
    /** Per-edge borders from tcPr (lnL/lnR/lnT/lnB); null = writer default hairlines. */
    val borders: TableBorders? = null,
    /** Cell text margins from tcPr marT/marB/marL/marR, in points (OOXML defaults 3.6/7.2). */
    val marginTopPt: Float = 3.6f,
    val marginBottomPt: Float = 3.6f,
    val marginLeftPt: Float = 7.2f,
    val marginRightPt: Float = 7.2f
)

/** One parsed table-cell edge (a:lnL/lnR/lnT/lnB inside tcPr). */
data class TableCellBorder(
    /** Resolved solid colour, or null when the edge uses a non-solid/unresolved fill. */
    val hex: String? = null,
    val widthPt: Float = 0.5f,
    val dash: List<Float> = emptyList(),
    /** Explicit noFill: draw nothing on this edge. */
    val none: Boolean = false
)

/** Per-edge cell borders; a null edge means unspecified (the writer default applies). */
data class TableBorders(
    val top: TableCellBorder? = null,
    val bottom: TableCellBorder? = null,
    val left: TableCellBorder? = null,
    val right: TableCellBorder? = null
)

/** A clickable region on a slide (shape hyperlink), in slide points from the top-left. */
data class PptxLink(
    val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
    val url: String
)

/** A slide comment (ppt/comments), positioned where the author placed it. */
data class PptxComment(
    val text: String,
    val xPt: Float = 0f,
    val yPt: Float = 0f,
    val author: String = ""
)

data class PptxSlide(
    val background: PptxFill? = null,
    val items: List<PptxItem>,
    /** Speaker notes (notesSlide body placeholder), flowed onto notes pages after the slide. */
    val notes: List<DocParagraph> = emptyList(),
    /** Reviewer comments attached to this slide. */
    val comments: List<PptxComment> = emptyList(),
    /** Shape-level hyperlinks (clickable regions) on this slide. */
    val links: List<PptxLink> = emptyList(),
    /** Slide is marked hidden (p:sld show="0"). Still rendered: everything the file contains is shown. */
    val hidden: Boolean = false,
    /** Title-placeholder text, when the slide has one (used for the PDF outline/bookmarks). */
    val title: String? = null
)

data class PptxModel(
    val pageWidthPt: Float,
    val pageHeightPt: Float,
    val slides: List<PptxSlide>,
    val media: Map<String, ByteArray>,
    /** Section names (p14:sectionLst) in deck order. */
    val sections: List<String> = emptyList()
)

private val CHAR_REPLACEMENTS = mapOf(
    '\u2192' to "->", '\u2190' to "<-", '\u2191' to "^", '\u2193' to "v",
    '\u2264' to "<=", '\u2265' to ">=", '\u2260' to "!=", '\u2248' to "~",
    '\u00D7' to "x", '\u00F7' to "/", '\u00B1' to "+/-", '\u221E' to "inf",
    '\u2212' to "-", '\u2013' to "-", '\u2014' to "-", '\u2018' to "'",
    '\u2019' to "'", '\u201C' to "\"", '\u201D' to "\"", '\u2026' to "...",
    '\u20B9' to "Rs.", '\u00A0' to " ", '\u202F' to " ", '\u2009' to " ",
    '\u200B' to "", '\uFEFF' to ""
)

/** Characters beyond Latin-1 that WinAnsiEncoding (the PDF standard fonts) can still show. */
private val WINANSI_EXTRA = setOf('\u2022', '\u20AC', '\u201A', '\u0192', '\u2026', '\u2020',
    '\u2021', '\u02C6', '\u2030', '\u0160', '\u2039', '\u0152', '\u017D', '\u2018', '\u2019',
    '\u201C', '\u201D', '\u2022', '\u2013', '\u2014', '\u02DC', '\u2122', '\u0161', '\u203A',
    '\u0153', '\u017E', '\u0178')

/**
 * Makes text safe for the PDF standard 14 fonts (WinAnsiEncoding): maps common
 * symbols to ASCII equivalents and drops anything unencodable instead of letting
 * the writer fail on the first exotic character.
 */
fun sanitizeForStandardFont(text: String): String {
    val sb = StringBuilder(text.length)
    for (c in text) {
        val replacement = CHAR_REPLACEMENTS[c]
        when {
            replacement != null -> sb.append(replacement)
            // C1 controls (0x7F..0x9F) have no WinAnsi glyphs; the encoder would reject them.
            c.code <= 0xFF && c !in '\u007F'..'\u009F' -> sb.append(c)
            c in WINANSI_EXTRA -> sb.append(c)
            else -> { /* drop unencodable glyphs (emoji, rare scripts) */ }
        }
    }
    return sb.toString()
}
