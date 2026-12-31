package com.treader.pdf.ui.reader

/** Single source of truth for highlight/sticky-note colours (were redeclared per file). */
object HighlightColors {
    const val DEFAULT = "#FFEA00"
    const val NOTE_YELLOW = "#FFD60A"

    /** Highlight palette (hex + display name), in picker order. */
    val PALETTE: List<Pair<String, String>> = listOf(
        DEFAULT to "Yellow",
        "#00E676" to "Green",
        "#FF4081" to "Pink",
        "#00B0FF" to "Blue"
    )
}
