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

data class TocEntry(val title: String, val pageIndex: Int, val depth: Int, val hasChildren: Boolean)

data class SearchMatch(val pageIndex: Int, val rect: RectF, val snippet: String)

class PdfTextEngine(private val document: PDDocument) {

    suspend fun extractToc(): List<TocEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<TocEntry>()
        val outline = document.documentCatalog.documentOutline ?: return@withContext result

        fun walk(node: PDOutlineItem?, depth: Int) {
            var current = node
            while (current != null) {
                val pageIndex = try {
                    val destPage = current.findDestinationPage(document)
                    if (destPage != null) document.pages.indexOf(destPage) else -1
                } catch (_: Exception) {
                    -1
                }
                if (pageIndex >= 0 && !current.title.isNullOrBlank()) {
                    result.add(
                        TocEntry(
                            title = current.title.trim(),
                            pageIndex = pageIndex,
                            depth = depth.coerceAtMost(3),
                            hasChildren = current.firstChild != null
                        )
                    )
                }
                walk(current.firstChild, depth + 1)
                current = current.nextSibling
            }
        }

        walk(outline.firstChild, 0)
        result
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

    suspend fun extractTextInRect(pageIndex: Int, normRect: RectF): String = withContext(Dispatchers.IO) {
        if (pageIndex < 0 || pageIndex >= document.numberOfPages) return@withContext ""
        val page = document.getPage(pageIndex)
        val pw = page.mediaBox.width.coerceAtLeast(1f)
        val ph = page.mediaBox.height.coerceAtLeast(1f)
        val sb = StringBuilder()

        val stripper = object : PDFTextStripper() {
            @Throws(IOException::class)
            override fun writeString(text: String, textPositions: List<TextPosition>) {
                for (tp in textPositions) {
                    val cx = (tp.xDirAdj + tp.widthDirAdj / 2f) / pw
                    val cy = (tp.yDirAdj - tp.heightDir / 2f) / ph
                    if (normRect.contains(cx, cy)) sb.append(tp.unicode)
                }
                if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
            }
        }
        stripper.startPage = pageIndex + 1
        stripper.endPage = pageIndex + 1
        try {
            stripper.getText(document)
        } catch (_: Exception) {
        }
        sb.toString().replace(Regex("\\s+"), " ").trim().take(240)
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
