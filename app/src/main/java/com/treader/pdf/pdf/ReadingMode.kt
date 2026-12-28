package com.treader.pdf.pdf

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter

enum class ReadingMode(val id: Int, val label: String) {
    NORMAL(0, "Normal (Paper)"),
    INVERTED_DARK(1, "Inverted Dark"),
    WARM_DIM(2, "Warm Dim");

    fun next(): ReadingMode = entries[(ordinal + 1) % entries.size]

    fun createColorFilter(): ColorMatrixColorFilter? = when (this) {
        NORMAL -> null
        INVERTED_DARK -> ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    -0.90f, 0f, 0f, 0f, 232f,
                    0f, -0.90f, 0f, 0f, 232f,
                    0f, 0f, -0.90f, 0f, 235f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
        WARM_DIM -> ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    0.82f, 0f, 0f, 0f, 10f,
                    0f, 0.77f, 0f, 0f, 6f,
                    0f, 0f, 0.65f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }

    companion object {
        fun fromId(id: Int): ReadingMode = entries.firstOrNull { it.id == id } ?: NORMAL
    }
}
