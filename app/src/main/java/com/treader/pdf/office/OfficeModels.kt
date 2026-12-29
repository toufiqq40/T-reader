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
    val underline: Boolean = false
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
    val numbered: Boolean = false
) {
    val plainText: String get() = runs.joinToString("") { it.text }
}

sealed interface DocBlock {
    data class Para(val paragraph: DocParagraph) : DocBlock
    data class Table(val rows: List<List<String>>, val colWeights: List<Float> = emptyList()) : DocBlock
    data class Image(val mediaPath: String) : DocBlock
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
    val media: Map<String, ByteArray>
)

sealed interface PptxItem {
    data class Text(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val insetLeftPt: Float, val insetRightPt: Float, val insetTopPt: Float,
        /** 0 top, 1 middle, 2 bottom. */
        val verticalAnchor: Int,
        val paragraphs: List<DocParagraph>
    ) : PptxItem

    data class Image(
        val xPt: Float, val yPt: Float, val wPt: Float, val hPt: Float,
        val mediaPath: String
    ) : PptxItem

    data class Table(
        val xPt: Float, val yPt: Float, val wPt: Float,
        val rows: List<List<String>>, val colWidthsPt: List<Float>
    ) : PptxItem
}

data class PptxSlide(val backgroundHex: String?, val items: List<PptxItem>)

data class PptxModel(
    val pageWidthPt: Float,
    val pageHeightPt: Float,
    val slides: List<PptxSlide>,
    val media: Map<String, ByteArray>
)

/**
 * Greedy word wrap. [measure] returns the rendered width of a string in the same
 * units as [maxWidth]. Words longer than a line are hard-split. Existing newlines
 * in [text] force breaks.
 */
fun wrapText(text: String, maxWidth: Float, measure: (String) -> Float): List<String> {
    if (maxWidth <= 0f) return listOf(text)
    val out = ArrayList<String>()
    for (segment in text.split("\n")) {
        val words = segment.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) {
            out.add("")
            continue
        }
        var line = ""
        fun flush() {
            if (line.isNotEmpty()) {
                out.add(line)
                line = ""
            }
        }
        for (word in words) {
            val candidate = if (line.isEmpty()) word else "$line $word"
            if (measure(candidate) <= maxWidth || line.isEmpty()) {
                line = candidate
                // Hard-split a single word that is wider than the whole line
                while (measure(line) > maxWidth && line.length > 1) {
                    var cut = line.length
                    while (cut > 1 && measure(line.substring(0, cut)) > maxWidth) cut--
                    out.add(line.substring(0, cut))
                    line = line.substring(cut)
                }
            } else {
                flush()
                line = word
                while (measure(line) > maxWidth && line.length > 1) {
                    var cut = line.length
                    while (cut > 1 && measure(line.substring(0, cut)) > maxWidth) cut--
                    out.add(line.substring(0, cut))
                    line = line.substring(cut)
                }
            }
        }
        flush()
    }
    return out
}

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
            c.code <= 0xFF -> sb.append(c)
            c in WINANSI_EXTRA -> sb.append(c)
            else -> { /* drop unencodable glyphs (emoji, rare scripts) */ }
        }
    }
    return sb.toString()
}
