package com.treader.pdf

import com.treader.pdf.office.DocBlock
import com.treader.pdf.office.OfficeParsers
import com.treader.pdf.office.PptxItem
import com.treader.pdf.office.normalizeOfficeText
import com.treader.pdf.office.sanitizeForStandardFont
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeLogicTest {

    private fun xml(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    private fun presentation(slideIds: String = ""): String = """
        <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
          <p:sldSz cx="9144000" cy="6858000"/>
          <p:sldIdLst>$slideIds</p:sldIdLst>
        </p:presentation>
    """.trimIndent()

    private fun presentationRels(): String = """
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide"
            Target="slides/slide1.xml"/>
        </Relationships>
    """.trimIndent()

    private fun slideWithTable(): String = """
        <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
          <p:cSld><p:spTree>
            <p:graphicFrame>
              <p:nvGraphicFramePr><p:cNvPr id="2" name="Table"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr>
              <p:xfrm><a:off x="0" y="0"/><a:ext cx="914400" cy="457200"/></p:xfrm>
              <a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table">
                <a:tbl>
                  <a:tblPr firstRow="0" bandRow="0"/>
                  <a:tblGrid><a:gridCol w="457200"/><a:gridCol w="457200"/></a:tblGrid>
                  <a:tr h="228600">
                    <a:tc>
                      <a:tcPr gridSpan="2" rowSpan="2" hMerge="1" vMerge="1" anchor="ctr">
                        <a:solidFill><a:srgbClr val="FF0000"/></a:solidFill>
                      </a:tcPr>
                      <a:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:t>Cell</a:t></a:r></a:p></a:txBody>
                    </a:tc>
                  </a:tr>
                </a:tbl>
              </a:graphicData></a:graphic>
            </p:graphicFrame>
          </p:spTree></p:cSld>
        </p:sld>
    """.trimIndent()

    @Test
    fun pptxCellSpanMergeAndAnchorComeFromTableCellProperties() {
        val model = OfficeParsers.parsePptx(
            mapOf(
                "ppt/presentation.xml" to xml(presentation("<p:sldId id=\"256\" r:id=\"rId1\"/>")),
                "ppt/_rels/presentation.xml.rels" to xml(presentationRels()),
                "ppt/slides/slide1.xml" to xml(slideWithTable())
            )
        )
        val table = model.slides.single().items.filterIsInstance<PptxItem.Table>().single()
        val cell = table.rows.single().single()
        assertEquals(2, cell.gridSpan)
        assertEquals(2, cell.rowSpan)
        assertTrue(cell.covered)
        assertEquals(1, cell.vAnchor)
        assertEquals("FF0000", cell.fillHex)
        assertEquals(2, table.colWidthsPt.size)
        table.colWidthsPt.forEach { assertEquals(36f, it, 0.01f) }
        assertEquals(18f, table.rowHeightsPt.single(), 0.01f)
    }

    @Test
    fun declaredButEmptySlideListDoesNotRestoreOrphanSlides() {
        val emptySlide = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
              <p:cSld><p:spTree/></p:cSld>
            </p:sld>
        """.trimIndent()
        val model = OfficeParsers.parsePptx(
            mapOf(
                "ppt/presentation.xml" to xml(presentation()),
                "ppt/_rels/presentation.xml.rels" to xml(presentationRels()),
                "ppt/slides/slide1.xml" to xml(emptySlide),
                "ppt/slides/slide2.xml" to xml(emptySlide)
            )
        )
        assertTrue(model.slides.isEmpty())
    }

    @Test
    fun emptyDocxParagraphsRemainInTheDocumentFlow() {
        val document = """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <w:body>
                <w:p/>
                <w:p><w:r><w:t>Text</w:t></w:r></w:p>
                <w:sectPr/>
              </w:body>
            </w:document>
        """.trimIndent()
        val model = OfficeParsers.parseDocx(mapOf("word/document.xml" to xml(document)))
        assertEquals(2, model.blocks.size)
        val first = model.blocks[0] as DocBlock.Para
        assertTrue(first.paragraph.runs.isEmpty())
        assertEquals("Text", (model.blocks[1] as DocBlock.Para).paragraph.plainText)
    }

    @Test
    fun unicodeNormalizationPreservesScriptsForEmbeddedFontFallback() {
        val bengali = "\u0995\u09CB\u09B2\u09BE"
        assertEquals("A $bengali ->", normalizeOfficeText("A $bengali →"))
        assertEquals("", sanitizeForStandardFont(bengali))
    }
}
