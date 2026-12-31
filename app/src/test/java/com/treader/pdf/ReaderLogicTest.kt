package com.treader.pdf

import android.graphics.RectF
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.pdf.PdfTextEngine
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.RenderSizing
import com.treader.pdf.pdf.WordToken
import com.treader.pdf.ui.reader.TextSelection
import com.treader.pdf.ui.reader.ZoomLayout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderLogicTest {

    // ---------- RenderSizing: zoomed pages must render ~1:1, not upscale a coarse bucket ----------

    @Test
    fun renderWidthAt1xIsLayoutWidth() {
        assertEquals(1080, RenderSizing.widthFor(1080, 1f, 4096))
    }

    @Test
    fun renderWidthScalesWithZoom() {
        // 2x on a 1080px layout needs a ~2160px bitmap (quantised up to a 256px step)
        assertEquals(2304, RenderSizing.widthFor(1080, 2f, 4096))
        // 4x needs ~4320px, capped at the engine maximum
        assertEquals(4096, RenderSizing.widthFor(1080, 4f, 4096))
    }

    @Test
    fun renderWidthNeverBelowLayoutOrAboveCap() {
        assertEquals(1280, RenderSizing.widthFor(720, 1.5f, 4096))
        assertTrue(RenderSizing.widthFor(2000, 4f, 4096) <= 4096)
        assertTrue(RenderSizing.widthFor(1080, 3f, 4096) >= 1080 * 3)
    }

    // ---------- Zoom-to-focus translation math (selection-handle auto-zoom) ----------

    @Test
    fun zoomTranslationKeepsCentreFixed() {
        // Focus already at the centre and desired at the centre: no translation needed.
        assertEquals(0f, ZoomLayout.targetTranslation(500f, 500f, 0f, 2.25f, 500f), 0.001f)
    }

    @Test
    fun zoomTranslationCentresAnOffCentreFocus() {
        // Pivot 500, focus at 800 (300 right of pivot), zoom 2x about it, want it at 500:
        // new translation = (500-500) - (800-500-0)*2 = -600.
        assertEquals(-600f, ZoomLayout.targetTranslation(800f, 500f, 0f, 2f, 500f), 0.001f)
    }

    @Test
    fun zoomTranslationAccountsForExistingTranslationAndDesiredOffset() {
        // Existing translation 100, focus 300 right of pivot, ratio 2.25, desired 120 above pivot:
        // (desired-pivot) - (focus-pivot-old)*ratio = -120 - (300-100)*2.25 = -570.
        assertEquals(-570f, ZoomLayout.targetTranslation(800f, 500f, 100f, 2.25f, 380f), 0.001f)
    }

    // ---------- Selection grip + loupe geometry (Acrobat-style handles) ----------

    @Test
    fun ligaturesExpandForSearchAndCopy() {
        fun n(s: String) = com.treader.pdf.pdf.normalizeLigatures(s)
        assertEquals("office", n("o\uFB03ce"))
        assertEquals("file", n("\uFB01le"))
        assertEquals("staff", n("\uFB05aff"))
        assertEquals("plain", n("plain"))
    }

    @Test
    fun loupePrefersAboveCaret() {
        // Page 1000 tall, loupe 260 tall, offset 100, margin 20: anchor at 600 -> 600-100-260=240
        assertEquals(240f, TextSelection.loupeTop(600f, 260f, 100f, 20f, 1000f), 0.001f)
    }

    @Test
    fun loupeDropsBelowCaretNearPageTop() {
        // Anchor at 120: above would be 120-100-260 = -240 (off page), so below at 120+100=220
        assertEquals(220f, TextSelection.loupeTop(120f, 260f, 100f, 20f, 1000f), 0.001f)
    }

    @Test
    fun loupeClampsInsideShortPage() {
        // Short page (400 tall): below-caret placement (220) exceeds max top (400-260-20=120)
        assertEquals(120f, TextSelection.loupeTop(120f, 260f, 100f, 20f, 400f), 0.001f)
    }

    @Test
    fun longPressSlidePicksNearerHandle() {
        // Finger on the left half of the pressed word -> start caret; right half -> end caret
        assertTrue(TextSelection.isStartHandleNear(105f, 100f, 160f))
        assertTrue(!TextSelection.isStartHandleNear(150f, 100f, 160f))
        assertTrue(TextSelection.isStartHandleNear(130f, 100f, 160f)) // tie -> start
    }

    // ---------- Reading mode cycling ----------

    @Test
    fun readingModeCyclesAndRoundTrips() {
        assertEquals(ReadingMode.INVERTED_DARK, ReadingMode.NORMAL.next())
        assertEquals(ReadingMode.NORMAL, ReadingMode.WARM_DIM.next())
        ReadingMode.entries.forEach { mode ->
            assertEquals(mode, ReadingMode.fromId(mode.id))
        }
        assertEquals(ReadingMode.NORMAL, ReadingMode.fromId(99))
    }

    // ---------- Highlight grouping ----------

    private fun ann(
        id: Long,
        top: Float,
        snippet: String = "some words",
        createdAt: Long = 1_000L,
        sticky: Boolean = false,
        pageIndex: Int = 0
    ) = AnnotationEntity(
        fileHash = "hash",
        pageIndex = pageIndex,
        left = 0.10f,
        top = top,
        right = 0.60f,
        bottom = top + 0.02f,
        colorHex = "#FFEA00",
        snippet = snippet,
        isStickyNote = sticky,
        createdAt = createdAt,
        id = id
    )

    @Test
    fun multiLineHighlightRowsShareOneTimestamp() {
        val rows = listOf(
            ann(id = 1, top = 0.10f, createdAt = 5_000L),
            ann(id = 2, top = 0.13f, createdAt = 5_000L),
            ann(id = 3, top = 0.16f, createdAt = 5_000L)
        )
        val groups = TextSelection.groupHighlights(rows)
        assertEquals(1, groups.size)
        assertEquals(3, groups[0].size)
    }

    @Test
    fun legacyAdjacentRowsWithSameSnippetGroupTogether() {
        val rows = listOf(
            ann(id = 1, top = 0.10f, createdAt = 5_000L),
            ann(id = 2, top = 0.125f, createdAt = 5_050L) // next line, same snippet, 50ms later
        )
        assertEquals(1, TextSelection.groupHighlights(rows).size)
    }

    @Test
    fun sameWordHighlightedTwiceFarApartStaysSeparate() {
        // The old grouping merged these: same snippet within 2s, regardless of position.
        val rows = listOf(
            ann(id = 1, top = 0.10f, snippet = "the", createdAt = 5_000L),
            ann(id = 2, top = 0.80f, snippet = "the", createdAt = 5_100L)
        )
        assertEquals(2, TextSelection.groupHighlights(rows).size)
    }

    @Test
    fun stickyNoteBetweenRowsBreaksTheGroup() {
        val rows = listOf(
            ann(id = 1, top = 0.10f, createdAt = 5_000L),
            ann(id = 2, top = 0.20f, createdAt = 5_001L, sticky = true),
            ann(id = 3, top = 0.13f, createdAt = 5_002L)
        )
        val groups = TextSelection.groupHighlights(rows)
        assertEquals(3, groups.size)
        assertTrue(groups[1][0].isStickyNote)
    }

    @Test
    fun crossPageHighlightIsSlicedPerPage() {
        val rows = listOf(
            ann(id = 1, top = 0.90f, pageIndex = 0, createdAt = 5_000L),
            ann(id = 2, top = 0.05f, pageIndex = 1, createdAt = 5_000L)
        )
        assertEquals(1, TextSelection.groupHighlights(rows).size)
        val byPage = TextSelection.highlightGroupsByPage(rows)
        assertEquals(listOf(1L), byPage[0]?.single()?.map { it.id })
        assertEquals(listOf(2L), byPage[1]?.single()?.map { it.id })
    }

    @Test
    fun differentSnippetsDoNotGroup() {
        val rows = listOf(
            ann(id = 1, top = 0.10f, snippet = "alpha", createdAt = 5_000L),
            ann(id = 2, top = 0.125f, snippet = "beta", createdAt = 5_010L)
        )
        assertEquals(2, TextSelection.groupHighlights(rows).size)
    }

    // ---------- PdfTextEngine.search over a document-less (preloaded) engine ----------

    private fun word(text: String) = WordToken(text, RectF(0f, 0f, 0.1f, 0.1f))

    @Test
    fun searchMatchesPhraseAcrossWordsAndLigatures() {
        val engine = PdfTextEngine(
            cachedPageCount = 2,
            preloadedWords = mapOf(
                0 to listOf(word("Hello"), word("brave"), word("new"), word("world")),
                1 to listOf(word("o\uFB03ce"), word("notes"))
            )
        )
        val phrase = runBlocking { engine.search("BRAVE NEW") }
        assertEquals(1, phrase.size)
        assertEquals(0, phrase[0].pageIndex)
        assertTrue(phrase[0].snippet.contains("brave new"))

        val ligature = runBlocking { engine.search("office") }
        assertEquals(1, ligature.size)
        assertEquals(1, ligature[0].pageIndex)
    }

    @Test
    fun searchReflectsPreloadedWordReplacement() {
        // The per-page search-text cache is keyed by list identity: preload()
        // swapping in a new word list must invalidate the cached text.
        val engine = PdfTextEngine(
            cachedPageCount = 1,
            preloadedWords = mapOf(0 to listOf(word("alpha")))
        )
        assertEquals(1, runBlocking { engine.search("alpha") }.size)
        engine.preload(mapOf(0 to listOf(word("beta"))), emptyMap(), 0)
        assertEquals(0, runBlocking { engine.search("alpha") }.size)
        assertEquals(1, runBlocking { engine.search("beta") }.size)
    }
}
