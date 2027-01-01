package com.treader.pdf.ui.reader

/**
 * Geometry of the movable right-edge page pill. Kept separate from the activity so the
 * mapping from "page N of M" to a vertical offset is pure and unit-testable.
 */
object PagePillGeometry {

    /** Vertical room the pill can travel inside its container, in px (never negative). */
    fun travel(containerHeight: Int, pillHeight: Int, margin: Int): Int =
        (containerHeight - pillHeight - 2 * margin).coerceAtLeast(0)

    /**
     * translationY placing the pill at [pageIndex] for a [total]-page document: the first
     * page sits at the top of the track, the last page at the bottom.
     */
    fun translationY(
        pageIndex: Int,
        total: Int,
        containerHeight: Int,
        pillHeight: Int,
        margin: Int
    ): Float {
        val travel = travel(containerHeight, pillHeight, margin)
        if (total <= 1 || travel <= 0) return 0f
        val frac = pageIndex.coerceIn(0, total - 1).toFloat() / (total - 1).toFloat()
        return frac * travel
    }
}
