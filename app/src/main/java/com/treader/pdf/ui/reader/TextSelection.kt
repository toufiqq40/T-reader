package com.treader.pdf.ui.reader

import android.graphics.RectF
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.pdf.WordToken
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Pure geometry for text selection and highlights. Rects are 0..1 page coordinates. */
object TextSelection {

    private fun sameLine(line: RectF, word: RectF): Boolean {
        val overlap = min(line.bottom, word.bottom) - max(line.top, word.top)
        // A big jump to the left means another column or line, even at the same height
        return overlap > 0.5f * min(line.height(), word.height()) && word.left > line.right - 0.02f
    }

    /**
     * One box per text line, exactly as tall as that line's words. Boxes are deliberately NOT
     * stretched to touch adjacent lines: Acrobat-style selection/highlight bands hug the glyphs
     * with the normal inter-line gap showing through (see reference screenshots).
     */
    fun lineRects(words: List<WordToken>, start: Int, end: Int): List<RectF> {
        val lines = mutableListOf<RectF>()
        if (start < 0 || words.isEmpty()) return lines
        for (i in start..end.coerceAtMost(words.lastIndex)) {
            val r = words[i].rect
            val last = lines.lastOrNull()
            if (last != null && sameLine(last, r)) last.union(r) else lines.add(RectF(r))
        }
        return lines
    }

    /** Which selection caret (start or end) a finger position is closer to, horizontally. */
    fun isStartHandleNear(fingerX: Float, startCaretX: Float, endCaretX: Float): Boolean =
        abs(fingerX - startCaretX) <= abs(fingerX - endCaretX)

    /**
     * Top edge of the magnifier loupe shown while dragging a selection handle. Preferred above
     * the caret; if that would leave the page, the loupe drops below the caret instead. Always
     * clamped inside the page. Pure math so it can be unit-tested without Android views.
     */
    fun loupeTop(anchorY: Float, loupeHeight: Float, offset: Float, margin: Float, pageHeight: Float): Float {
        var top = anchorY - offset - loupeHeight
        if (top < margin) top = anchorY + offset
        return top.coerceIn(margin, (pageHeight - loupeHeight - margin).coerceAtLeast(margin))
    }

    /** Closes the small gaps between consecutive line boxes. */
    fun join(rects: List<RectF>): List<RectF> {
        val out = rects.map { RectF(it) }.sortedWith(compareBy<RectF>({ it.top }, { it.left }))
        for (i in 0 until out.size - 1) {
            val a = out[i]
            val b = out[i + 1]
            val gap = b.top - a.bottom
            val sideBySide = min(a.right, b.right) - max(a.left, b.left) <= 0f
            if (!sideBySide && gap > 0f && gap < min(a.height(), b.height())) {
                val mid = a.bottom + gap / 2f
                a.bottom = mid
                b.top = mid
            }
        }
        return out
    }

    /**
     * Index of the word closest to the point, or -1 if there are no words.
     * [aspect] is page height / width, so both axes are measured in the same unit.
     */
    fun nearestWord(words: List<WordToken>, x: Float, y: Float, aspect: Float, maxDistance: Float = Float.MAX_VALUE): Int {
        var best = -1
        var bestDistance = maxDistance
        for (i in words.indices) {
            val r = words[i].rect
            val dx = max(0f, max(r.left - x, x - r.right))
            val dy = max(0f, max(r.top - y, y - r.bottom)) * aspect
            // Vertical distance counts more, so a drag stays on the line under the finger
            val d = hypot(dx, dy * 3f)
            if (d < bestDistance || (best < 0 && d <= bestDistance)) {
                bestDistance = d
                best = i
            }
        }
        return best
    }

    /**
     * Groups the rows that make up one highlight (one row per text line). Older versions saved
     * each line a few milliseconds apart with the same snippet, so those are joined too.
     */
    fun groupHighlights(all: List<AnnotationEntity>): List<List<AnnotationEntity>> {
        val groups = mutableListOf<MutableList<AnnotationEntity>>()
        for (a in all.sortedWith(compareBy<AnnotationEntity>({ it.pageIndex }, { it.createdAt }, { it.id }))) {
            val last = groups.lastOrNull()
            val head = last?.last()
            // Rows saved by one multi-line highlight share the exact same timestamp; legacy
            // rows a few ms apart only join when they also sit on the very next line, so
            // highlighting the same short word twice in different places stays two highlights.
            val nextLineDown = head != null &&
                abs(a.top - head.bottom) < max(head.bottom - head.top, a.bottom - a.top) * 1.5f &&
                min(head.right, a.right) - max(head.left, a.left) > 0f
            val joins = head != null && !a.isStickyNote && !head.isStickyNote &&
                (head.pageIndex == a.pageIndex ||
                    (head.createdAt == a.createdAt && a.pageIndex - head.pageIndex in 1..2)) &&
                (head.createdAt == a.createdAt ||
                    (nextLineDown && a.snippet.isNotBlank() && a.snippet == head.snippet &&
                        abs(a.createdAt - head.createdAt) < 2000L))
            if (joins) last!!.add(a) else groups.add(mutableListOf(a))
        }
        return groups
    }

    /**
     * [groupHighlights] sliced per page: a highlight spanning a page break contributes
     * a sub-list holding only its rows on each page it touches, bucketed under that
     * page. Bucketing whole groups by their first row's page (the old behaviour) drew
     * later-page rows on the first page and left them missing on their own page.
     */
    fun highlightGroupsByPage(all: List<AnnotationEntity>): Map<Int, List<List<AnnotationEntity>>> =
        groupHighlights(all)
            .flatMap { group -> group.groupBy { it.pageIndex }.entries }
            .groupBy({ it.key }, { it.value })

    /**
     * The caret (selection bar) belongs to the edge word itself: a highlight bar drawn from the
     * joined line box is stretched halfway into the neighbouring line and over tall neighbours,
     * so bars are anchored to [word]'s exact top/bottom instead.
     */
    fun handleWordRect(words: List<WordToken>, index: Int): RectF? =
        words.getOrNull(index)?.let { RectF(it.rect) }
}
