package com.treader.pdf.pdf

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Tree node for collapsible chapters in Table of Contents */
data class TocNode(
    val title: String,
    val pageIndex: Int,
    val depth: Int,
    val children: List<TocNode> = emptyList(),
    var isExpanded: Boolean = false
)

data class SearchMatch(val pageIndex: Int, val rect: RectF, val snippet: String)

data class TextSelectionResult(val text: String, val lineRects: List<RectF>, val unionRect: RectF)

class PdfTextEngine(private val document: PDDocument) {

    suspend fun extractTocTree(): List<TocNode> = withContext(Dispatchers.IO) {
        val outline = document.documentCatalog.documentOutline ?: return@withContext emptyList()

        fun buildChildren(first: PDOutlineItem?, depth: Int): List<TocNode> {
            val list = mutableListOf<TocNode>()
            var current = first
            while (current != null) {
                val pageIndex = try {
                    val destPage = current.findDestinationPage(document)
                    if (destPage != null) document.pages.indexOf(destPage) else -1
                } catch (_: Exception) {
                    -1
                }
                val children = if (depth < 4) buildChildren(current.firstChild, depth + 1) else emptyList()
                val title = current.title?.trim().orEmpty()
                if (title.isNotEmpty() && (pageIndex >= 0 || children.isNotEmpty())) {
                    val fallbackPage = if (pageIndex >= 0) pageIndex else children.firstOrNull()?.pageIndex ?: 0
                    list.add(TocNode(title, fallbackPage, depth, children, isExpanded = false))
                }
                current = current.nextSibling
            }
            return list
        }

        buildChildren(outline.firstChild, 0)
    }

    suspend fun search(query: String): List<SearchMatch> = withContext(Dispatchers.IO) {
        val needle = query.trim()
        if (needle.length < 2) return@withContext emptyList()
        val matches = mutableListOf<SearchMatch>()
        val lowerNeedle = needle.lowercase()

        for (pageIdx in 0 until document.numberOfPages) {
            val page = document.getPage(pageIdx)
            val pw = page.mediaBox.width.coerceAtLeast(1f)
            val ph = page.mediaBox.height.coerceAtLeast(1f)

            val positionedChars = mutableListOf<Pair<Char, RectF>>()
            val stripper = object : PDFTextStripper() {
                @Throws(IOException::class)
                override fun writeString(text: String, textPositions: List<TextPosition>) {
                    for (tp in textPositions) {
                        val ch = tp.unicode?.firstOrNull() ?: continue
                        val rect = RectF(
                            (tp.xDirAdj / pw).coerceIn(0f, 1f),
                            ((tp.yDirAdj - tp.heightDir) / ph).coerceIn(0f, 1f),
                            ((tp.xDirAdj + tp.widthDirAdj) / pw).coerceIn(0f, 1f),
                            ((tp.yDirAdj + 2f) / ph).coerceIn(0f, 1f)
                        )
                        positionedChars.add(ch to rect)
                    }
                    positionedChars.add(' ' to RectF())
                }
            }
            stripper.startPage = pageIdx + 1
            stripper.endPage = pageIdx + 1
            try {
                stripper.getText(document)
            } catch (_: Exception) {
                continue
            }

            if (positionedChars.isEmpty()) continue
            val fullText = buildString(positionedChars.size) { positionedChars.forEach { append(it.first) } }
            val lowerText = fullText.lowercase()
            var start = 0
            while (true) {
                val found = lowerText.indexOf(lowerNeedle, start)
                if (found < 0) break
                val end = (found + lowerNeedle.length - 1).coerceAtMost(positionedChars.lastIndex)

                var minL = 1f; var minT = 1f; var maxR = 0f; var maxB = 0f; var valid = false
                for (i in found..end) {
                    val r = positionedChars[i].second
                    if (r.width() > 0f && r.height() > 0f) {
                        minL = minOf(minL, r.left); minT = minOf(minT, r.top)
                        maxR = maxOf(maxR, r.right); maxB = maxOf(maxB, r.bottom)
                        valid = true
                    }
                }
                if (valid) {
                    val ctxStart = (found - 18).coerceAtLeast(0)
                    val ctxEnd = (end + 24).coerceAtMost(fullText.length)
                    val snippet = fullText.substring(ctxStart, ctxEnd).replace(Regex("\\s+"), " ").trim()
                    matches.add(SearchMatch(pageIdx, RectF(minL, minT, maxR, maxB), snippet))
                }
                start = found + lowerNeedle.length
            }
            if (matches.size >= 300) break
        }
        matches
    }

    /**
     * Extracts exact text and line-by-line normalized rectangles inside a dragged region
     * so users can cleanly copy or highlight real text passages.
     */
    suspend fun selectTextInRect(pageIndex: Int, normRect: RectF): TextSelectionResult? =
        withContext(Dispatchers.IO) {
            if (pageIndex < 0 || pageIndex >= document.numberOfPages) return@withContext null
            val page = document.getPage(pageIndex)
            val pw = page.mediaBox.width.coerceAtLeast(1f)
            val ph = page.mediaBox.height.coerceAtLeast(1f)

            val sb = StringBuilder()
            val lines = mutableListOf<RectF>()
            var curLine: RectF? = null

            val stripper = object : PDFTextStripper() {
                @Throws(IOException::class)
                override fun writeString(text: String, textPositions: List<TextPosition>) {
                    var addedInRun = false
                    for (tp in textPositions) {
                        val l = (tp.xDirAdj / pw).coerceIn(0f, 1f)
                        val t = ((tp.yDirAdj - tp.heightDir) / ph).coerceIn(0f, 1f)
                        val r = ((tp.xDirAdj + tp.widthDirAdj) / pw).coerceIn(0f, 1f)
                        val b = ((tp.yDirAdj + 2f) / ph).coerceIn(0f, 1f)
                        val cx = (l + r) / 2f
                        val cy = (t + b) / 2f
                        if (normRect.contains(cx, cy)) {
                            sb.append(tp.unicode)
                            addedInRun = true
                            val existing = curLine
                            if (existing == null || kotlin.math.abs(t - existing.top) > 0.018f) {
                                curLine = RectF(l, t, r, b)
                                lines.add(curLine!!)
                            } else {
                                existing.union(l, t, r, b)
                            }
                        }
                    }
                    if (addedInRun && sb.isNotEmpty() && sb.last() != ' ') {
                        sb.append(' ')
                    }
                }
            }
            stripper.startPage = pageIndex + 1
            stripper.endPage = pageIndex + 1
            try {
                stripper.getText(document)
            } catch (_: Exception) {
                return@withContext null
            }

            val cleanText = sb.toString().replace(Regex("\\s+"), " ").trim()
            if (cleanText.isEmpty() || lines.isEmpty()) return@withContext null

            val union = RectF(lines.first())
            for (lr in lines) union.union(lr)
            TextSelectionResult(cleanText, lines, union)
        }

    fun close() {
        try { document.close() } catch (_: Exception) {}
    }

    companion object {
        suspend fun open(context: Context, uri: Uri): PdfTextEngine? = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    PdfTextEngine(PDDocument.load(stream))
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
