package com.treader.pdf

import com.treader.pdf.data.store.DocumentVault
import com.treader.pdf.ui.reader.PagePillGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the pure maths behind two of the reader fixes: the private document vault's
 * naming (what makes a file survive the closing of the app it came from) and the page
 * pill's position on its track (now spring-driven, so the target must be exact).
 */
class VaultAndPillTest {

    // ---------- DocumentVault: one stable private copy per source document ----------

    @Test
    fun vaultFolderIsStableForTheSameSourceUri() {
        val a = DocumentVault.vaultDirName("content://com.android.chrome/1")
        val b = DocumentVault.vaultDirName("content://com.android.chrome/1")
        assertEquals(a, b)
        assertTrue("a legal path segment", a.all { it.isLetterOrDigit() })
    }

    @Test
    fun vaultFolderDiffersPerSourceSoTwoFilesNeverCollide() {
        assertNotEquals(
            DocumentVault.vaultDirName("content://x/1"),
            DocumentVault.vaultDirName("content://x/2")
        )
        assertNotEquals(
            // Same file name from two different apps must not share a copy.
            DocumentVault.vaultDirName("content://com.whatsapp/1"),
            DocumentVault.vaultDirName("content://com.android.chrome/1")
        )
    }

    @Test
    fun vaultFileNameKeepsTheExtensionSoOfficeFilesStillDetect() {
        assertEquals("pdf", DocumentVault.vaultFileName("Lecture 3.PDF").substringAfterLast('.'))
        assertEquals("docx", DocumentVault.vaultFileName("thesis.docx").substringAfterLast('.'))
        assertEquals("pptx", DocumentVault.vaultFileName("slides.pptx").substringAfterLast('.'))
    }

    @Test
    fun vaultFileNameSurvivesMissingOrJunkDisplayNames() {
        // No display name at all: still a usable file name.
        val bare = DocumentVault.vaultFileName(null)
        assertTrue(bare.isNotBlank())
        assertTrue(!bare.contains('/'))

        // Pathological provider names cannot leak separators, traversal or brackets into a path.
        val junk = DocumentVault.vaultFileName("../../etc/pa<ss>wd?? .pdf")
        assertTrue("no separator: $junk", !junk.contains('/'))
        assertTrue("no traversal: $junk", !junk.startsWith(".") && !junk.contains(".."))
        assertTrue("no angle brackets: $junk", !junk.contains('<'))
        assertEquals("pdf", junk.substringAfterLast('.'))
    }

    @Test
    fun vaultFileNameIsBounded() {
        val long = DocumentVault.vaultFileName("a".repeat(400) + ".pdf")
        assertTrue("name must stay short: ${long.length}", long.length <= 64 + 1 + 5)
    }

    @Test
    fun vaultFileNameKeepsDottedTitlesIntact() {
        // The copy's name is the fallback when the provider can no longer answer, so it has
        // to look like the original document, not a mangled one.
        assertEquals("No 3.Summing Amp.pdf", DocumentVault.vaultFileName("No 3.Summing Amp.pdf"))
        assertEquals("Ch.1 Notes.pdf", DocumentVault.vaultFileName("Ch.1 Notes.pdf"))
    }

    // ---------- PagePillGeometry: where the pill sits for "page N of M" ----------

    @Test
    fun travelIsNeverNegative() {
        // A pill taller than its container must not produce a negative track.
        assertEquals(0, PagePillGeometry.travel(containerHeight = 100, pillHeight = 120, margin = 8))
    }

    @Test
    fun firstPageSitsAtTopAndLastPageAtBottom() {
        val travel = PagePillGeometry.travel(1000, 40, 12).toFloat()
        assertEquals(0f, PagePillGeometry.translationY(0, 10, 1000, 40, 12), 0.001f)
        assertEquals(travel, PagePillGeometry.translationY(9, 10, 1000, 40, 12), 0.001f)
    }

    @Test
    fun middlePageIsHalfwayAlongTheTrack() {
        val travel = PagePillGeometry.travel(1000, 40, 12).toFloat()
        assertEquals(travel / 2f, PagePillGeometry.translationY(5, 11, 1000, 40, 12), 0.001f)
    }

    @Test
    fun singlePageDocumentKeepsThePillStill() {
        assertEquals(0f, PagePillGeometry.translationY(0, 1, 1000, 40, 12), 0.001f)
    }

    @Test
    fun outOfRangePagesAreClampedInsideTheTrack() {
        val travel = PagePillGeometry.travel(1000, 40, 12).toFloat()
        assertEquals(0f, PagePillGeometry.translationY(-3, 10, 1000, 40, 12), 0.001f)
        assertEquals(travel, PagePillGeometry.translationY(99, 10, 1000, 40, 12), 0.001f)
    }

    @Test
    fun pillPositionGrowsMonotonicallyWithPageNumber() {
        var previous = -1f
        for (page in 0 until 40) {
            val y = PagePillGeometry.translationY(page, 40, 1200, 44, 10)
            assertTrue("page $page moved backwards", y > previous)
            previous = y
        }
    }
}
