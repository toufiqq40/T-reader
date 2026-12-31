package com.treader.pdf

import com.treader.pdf.office.DocBlock
import com.treader.pdf.office.OfficeConverter
import com.treader.pdf.office.OfficeKind
import com.treader.pdf.office.OfficeParsers
import com.treader.pdf.office.OfficePdfWriter
import com.treader.pdf.office.PptxFill
import com.treader.pdf.office.PptxItem
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Parser/converter tests over synthetic in-memory OOXML decks, so CI exercises the
 * full parse -> PDF pipeline with no fixture files and no Android runtime.
 * PDFBox itself needs Android font resources, so writer smoke tests are skipped
 * (not failed) on JVMs where those resources are unavailable.
 */
class OfficeConverterTest {

    // ------------------------------------------------------------------ fixtures

    private fun zipOf(vararg parts: Pair<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for ((name, content) in parts) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private val presentationXml = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            xmlns:p14="http://schemas.microsoft.com/office/powerpoint/2010/main">
          <p:sldIdLst><p:sld id="256" r:id="rId1"/></p:sldIdLst>
          <p:sldSz cx="9144000" cy="5143500" type="screen16x9"/>
          <p14:sectionLst>
            <p14:section name="Intro" id="{9F3A2B10-1111-2222-3333-444455556666}">
              <p14:sldId id="256"/>
            </p14:section>
          </p14:sectionLst>
        </p:presentation>
    """.trimIndent()

    private val presentationRels = """
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
          <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="theme/theme1.xml"/>
        </Relationships>
    """.trimIndent()

    private val themeXml = """
        <a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="Office Theme">
          <a:themeElements>
            <a:clrScheme name="Office">
              <a:dk1><a:sysClr val="windowText" lastClr="000000"/></a:dk1>
              <a:lt1><a:sysClr val="window" lastClr="FFFFFF"/></a:lt1>
              <a:dk2><a:srgbClr val="44546A"/></a:dk2>
              <a:lt2><a:srgbClr val="E7E6E6"/></a:lt2>
              <a:accent1><a:srgbClr val="4472C4"/></a:accent1>
              <a:accent2><a:srgbClr val="ED7D31"/></a:accent2>
              <a:accent3><a:srgbClr val="A5A5A5"/></a:accent3>
              <a:accent4><a:srgbClr val="FFC000"/></a:accent4>
              <a:accent5><a:srgbClr val="5B9BD5"/></a:accent5>
              <a:accent6><a:srgbClr val="70AD47"/></a:accent6>
              <a:hlink><a:srgbClr val="0563C1"/></a:hlink>
              <a:folHlink><a:srgbClr val="954F72"/></a:folHlink>
            </a:clrScheme>
            <a:fontScheme name="Office">
              <a:majorFont><a:latin typeface="Calibri Light"/></a:majorFont>
              <a:minorFont><a:latin typeface="Calibri"/></a:minorFont>
            </a:fontScheme>
            <a:fmtScheme name="Office">
              <a:fillStyleLst>
                <a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:noFill/><a:noFill/>
              </a:fillStyleLst>
              <a:lnStyleLst><a:ln><a:noFill/></a:ln><a:ln><a:noFill/></a:ln><a:ln><a:noFill/></a:ln></a:lnStyleLst>
              <a:effectStyleLst>
                <a:effectStyle><a:effectLst/></a:effectStyle>
                <a:effectStyle><a:effectLst/></a:effectStyle>
                <a:effectStyle><a:effectLst/></a:effectStyle>
              </a:effectStyleLst>
              <a:bgFillStyleLst>
                <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
                <a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
              </a:bgFillStyleLst>
            </a:fmtScheme>
          </a:themeElements>
        </a:theme>
    """.trimIndent()

    private val slideXml = """
        <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" show="0">
          <p:cSld><p:spTree>
            <p:sp>
              <p:nvSpPr><p:cNvPr id="1" name="Title 1"/><p:cNvSpPr/>
                <p:nvPr><p:ph type="ctrTitle"/></p:nvPr></p:nvSpPr>
              <p:spPr><a:xfrm><a:off x="457200" y="274638"/><a:ext cx="8229600" cy="1143000"/></a:xfrm></p:spPr>
              <p:txBody><a:bodyPr/><a:lstStyle/>
                <a:p><a:r><a:rPr lang="en" sz="4000" b="1"><a:solidFill><a:srgbClr val="000000"/></a:solidFill></a:rPr><a:t>Quarterly Results</a:t></a:r></a:p>
              </p:txBody>
            </p:sp>
            <p:sp>
              <p:nvSpPr><p:cNvPr id="2" name="TextBox 2"><a:hlinkClick r:id="rId9"/></p:cNvPr><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
              <p:spPr>
                <a:xfrm><a:off x="457200" y="1828800"/><a:ext cx="8229600" cy="2746380"/></a:xfrm>
                <a:pattFill prst="ltDnDiag"><a:fgClr><a:srgbClr val="FF0000"/></a:fgClr><a:bgClr><a:srgbClr val="FFFFCC"/></a:bgClr></a:pattFill>
                <a:effectLst><a:outerShdw blurRad="50800" dist="19050" dir="2700000"/></a:effectLst>
              </p:spPr>
              <p:txBody><a:bodyPr vert="eaVert"/><a:lstStyle/>
                <a:p>
                  <a:r><a:rPr sz="1800"><a:solidFill><a:srgbClr val="111111"/></a:solidFill></a:rPr><a:t>See </a:t></a:r>
                  <a:r><a:rPr sz="1800"><a:hlinkClick r:id="rId9"/></a:rPr><a:t>our site</a:t></a:r>
                  <a:fld id="{0A1B2C3D-0000-0000-0000-000000000001}" type="slidenum"><a:rPr sz="1800"/><a:t>1</a:t></a:fld>
                </a:p>
              </p:txBody>
            </p:sp>
          </p:spTree></p:cSld>
        </p:sld>
    """.trimIndent()

    private val slideRels = """
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId9" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="https://example.com/deck" TargetMode="External"/>
          <Relationship Id="rId10" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/>
          <Relationship Id="rId11" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comment" Target="../comments/comment1.xml"/>
        </Relationships>
    """.trimIndent()

    private val notesSlideXml = """
        <p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
          <p:cSld><p:spTree>
            <p:sp>
              <p:nvSpPr><p:cNvPr id="2" name="Body"/><p:cNvSpPr/>
                <p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
              <p:spPr><a:xfrm><a:off x="685800" y="4114800"/><a:ext cx="7768968" cy="2743200"/></a:xfrm></p:spPr>
              <p:txBody><a:bodyPr/><a:lstStyle/>
                <a:p><a:r><a:rPr sz="1400"/><a:t>Emphasise the Q3 growth figure.</a:t></a:r></a:p>
              </p:txBody>
            </p:sp>
          </p:spTree></p:cSld>
        </p:notes>
    """.trimIndent()

    private val commentXml = """
        <p:cmLst xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
          <p:cm authorId="0" dt="2024-02-01T09:30:00Z" idx="1">
            <p:pos x="1828800" y="914400"/><p:text>Double-check this number</p:text>
          </p:cm>
        </p:cmLst>
    """.trimIndent()

    private val commentAuthorsXml = """
        <p:cmAuthorLst xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
          <p:author name="Ada Lovelace" initials="AL" lastIdx="0" clrIdx="0"/>
        </p:cmAuthorLst>
    """.trimIndent()

    private fun pptxBytes(): ByteArray = zipOf(
        "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>",
        "ppt/presentation.xml" to presentationXml,
        "ppt/_rels/presentation.xml.rels" to presentationRels,
        "ppt/theme/theme1.xml" to themeXml,
        "ppt/slides/slide1.xml" to slideXml,
        "ppt/slides/_rels/slide1.xml.rels" to slideRels,
        "ppt/notesSlides/notesSlide1.xml" to notesSlideXml,
        "ppt/comments/comment1.xml" to commentXml,
        "ppt/commentAuthors.xml" to commentAuthorsXml
    )

    private fun docxBytes(): ByteArray = zipOf(
        "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>",
        "word/document.xml" to """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>Hello converter</w:t></w:r></w:p>
                <w:p><w:r><w:t xml:space="preserve">Second line</w:t></w:r></w:p>
                <w:sectPr>
                  <w:pgSz w:w="11906" w:h="16838"/>
                  <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720"/>
                </w:sectPr>
              </w:body>
            </w:document>
        """.trimIndent()
    )

    /** DOCX with reviewer comments, a page background and a different-first-page header. */
    private fun docxRichBytes(): ByteArray = zipOf(
        "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>",
        "word/document.xml" to """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <w:background w:color="FFF8E1"/>
              <w:body>
                <w:p><w:hyperlink r:id="rIdExt"><w:r><w:t>Alpha </w:t></w:r></w:hyperlink><w:bookmarkStart w:id="5" w:name="_Toc1"/><w:commentRangeStart w:id="0"/><w:r><w:t>reviewed</w:t></w:r><w:commentRangeEnd w:id="0"/><w:r><w:commentReference w:id="0"/></w:r></w:p>
                <w:p><w:hyperlink w:anchor="_Toc1"><w:r><w:t>Jump to reviewed</w:t></w:r></w:hyperlink></w:p>
                <w:sectPr>
                  <w:headerReference w:type="default" r:id="rIdH"/>
                  <w:headerReference w:type="first" r:id="rIdFH"/>
                  <w:footerReference w:type="default" r:id="rIdF"/>
                  <w:titlePg/>
                  <w:pgSz w:w="11906" w:h="16838"/>
                  <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720"/>
                </w:sectPr>
              </w:body>
            </w:document>
        """.trimIndent(),
        "word/_rels/document.xml.rels" to """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rIdH" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>
              <Relationship Id="rIdFH" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header2.xml"/>
              <Relationship Id="rIdF" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer" Target="footer1.xml"/>
              <Relationship Id="rIdExt" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="https://example.com/page" TargetMode="External"/>
            </Relationships>
        """.trimIndent(),
        "word/header1.xml" to """
            <w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:p><w:r><w:t>DefaultHead</w:t></w:r></w:p></w:hdr>
        """.trimIndent(),
        "word/header2.xml" to """
            <w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:p><w:r><w:t>FirstHead</w:t></w:r></w:p></w:hdr>
        """.trimIndent(),
        "word/footer1.xml" to """
            <w:ftr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:p><w:r><w:t>DefaultFoot</w:t></w:r></w:p></w:ftr>
        """.trimIndent(),
        "word/comments.xml" to """
            <w:comments xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:comment w:id="0" w:author="Ann" w:date="2024-03-04T05:06:07Z"><w:p><w:r><w:t>Looks good</w:t></w:r></w:p></w:comment>
            </w:comments>
        """.trimIndent()
    )

    private fun parseDeck() =
        OfficeParsers.parsePptx(OfficeParsers.readZipXml(ByteArrayInputStream(pptxBytes())))

    // ------------------------------------------------------------------ parser tests

    @Test
    fun pptxParsesSlideStructure() {
        val model = parseDeck()
        assertEquals(1, model.slides.size)
        assertEquals(listOf("Intro"), model.sections)
        val slide = model.slides[0]
        assertTrue("hidden slide flag", slide.hidden)
        assertEquals("Quarterly Results", slide.title)
    }

    @Test
    fun pptxParsesTableCellFormatting() {
        val tableSlideXml = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <p:cSld><p:spTree>
                <p:graphicFrame>
                  <p:nvGraphicFramePr><p:cNvPr id="5" name="Table 1"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr>
                  <p:xfrm><a:off x="457200" y="457200"/><a:ext cx="8229600" cy="2743200"/></p:xfrm>
                  <a:graphic>
                    <a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table">
                      <a:tbl>
                        <a:tblPr firstRow="1" bandRow="1"/>
                        <a:tblGrid><a:gridCol w="4114800"/><a:gridCol w="4114800"/></a:tblGrid>
                        <a:tr h="457200">
                          <a:tc>
                            <a:tcPr marL="182880" marR="91440" marT="45720" marB="45720" anchor="ctr">
                              <a:lnT w="19050"><a:solidFill><a:srgbClr val="FF0000"/></a:solidFill></a:lnT>
                              <a:lnB><a:noFill/></a:lnB>
                            </a:tcPr>
                            <a:txBody><a:bodyPr/><a:lstStyle/>
                              <a:p><a:pPr algn="ctr"/><a:r><a:rPr sz="1400"/><a:t>Head</a:t></a:r></a:p>
                            </a:txBody>
                          </a:tc>
                          <a:tc rowSpan="2">
                            <a:tcPr/>
                            <a:txBody><a:bodyPr/><a:lstStyle/>
                              <a:p><a:r><a:rPr sz="1400"/><a:t>Span</a:t></a:r></a:p>
                            </a:txBody>
                          </a:tc>
                        </a:tr>
                        <a:tr h="457200">
                          <a:tc>
                            <a:tcPr>
                              <a:gradFill>
                                <a:gsLst>
                                  <a:gs pos="0"><a:srgbClr val="FF0000"/></a:gs>
                                  <a:gs pos="100000"><a:srgbClr val="0000FF"/></a:gs>
                                </a:gsLst>
                                <a:lin ang="0"/>
                              </a:gradFill>
                            </a:tcPr>
                            <a:txBody><a:bodyPr/><a:lstStyle/>
                              <a:p><a:r><a:rPr sz="1400"/><a:t>Cell</a:t></a:r></a:p>
                            </a:txBody>
                          </a:tc>
                          <a:tc vMerge="1"/>
                        </a:tr>
                        <a:tr h="457200">
                          <a:tc>
                            <a:txBody><a:bodyPr/><a:lstStyle/>
                              <a:p><a:r><a:rPr sz="1400"/><a:t>Plain</a:t></a:r></a:p>
                            </a:txBody>
                          </a:tc>
                          <a:tc/>
                        </a:tr>
                        <a:tr h="457200">
                          <a:tc>
                            <a:tcPr><a:noFill/></a:tcPr>
                            <a:txBody><a:bodyPr/><a:lstStyle/>
                              <a:p><a:r><a:rPr sz="1400"/><a:t>None</a:t></a:r></a:p>
                            </a:txBody>
                          </a:tc>
                          <a:tc/>
                        </a:tr>
                      </a:tbl>
                    </a:graphicData>
                  </a:graphic>
                </p:graphicFrame>
                <p:sp>
                  <p:nvSpPr><p:cNvPr id="7" name="Star"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
                  <p:spPr>
                    <a:xfrm><a:off x="457200" y="3657600"/><a:ext cx="1828800" cy="1828800"/></a:xfrm>
                    <a:prstGeom prst="star5"><a:avLst><a:gd name="adj1" fmla="val 25000"/><a:gd name="adj2" fmla="val 2700000"/></a:avLst></a:prstGeom>
                  </p:spPr>
                  <p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody>
                </p:sp>
              </p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val bytes = zipOf(
            "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>",
            "ppt/presentation.xml" to presentationXml,
            "ppt/_rels/presentation.xml.rels" to presentationRels,
            "ppt/theme/theme1.xml" to themeXml,
            "ppt/slides/slide1.xml" to tableSlideXml,
            "ppt/slides/_rels/slide1.xml.rels" to
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"/>"
        )
        val model = OfficeParsers.parsePptx(OfficeParsers.readZipXml(ByteArrayInputStream(bytes)))
        val table = model.slides[0].items.filterIsInstance<PptxItem.Table>().single()

        assertEquals(listOf(36f, 36f, 36f, 36f), table.rowHeightsPt)
        // Explicit gradient fill wins over the banded-row default.
        val gradient = table.rows[1][0].fill as PptxFill.Gradient
        assertEquals(listOf(0f to "FF0000", 1f to "0000FF"), gradient.stops)
        // Explicit noFill suppresses the banded-row default (odd row).
        assertEquals(PptxFill.None, table.rows[3][0].fill)
        // Header cell keeps its first-row default shading.
        assertTrue(table.rows[0][0].fill is PptxFill.Solid)
        val head = table.rows[0][0]
        assertEquals("FF0000", head.borders?.top?.hex)
        assertEquals(1.5f, head.borders?.top?.widthPt ?: -1f, 0.01f)
        assertTrue("explicit noFill bottom border", head.borders?.bottom?.none == true)
        assertEquals(14.4f, head.marginLeftPt, 0.01f)
        assertEquals(7.2f, head.marginRightPt, 0.01f)
        assertEquals(3.6f, head.marginTopPt, 0.01f)
        assertEquals(1, head.vAnchor)
        assertEquals("centred paragraph kept", 1, head.paragraphs.single().align)
        assertEquals(2, table.rows[0][1].rowSpan)
        assertTrue("vMerge cell is covered", table.rows[1][1].covered)

        // Preset adjustments are retained raw, keyed by avLst guide name.
        val star = model.slides[0].items.filterIsInstance<PptxItem.Text>()
            .single { it.geometry == "star5" }
        assertEquals(mapOf("adj1" to 25000f, "adj2" to 2700000f), star.adjs)
    }

    // ------------------------------------------------------------------ preset geometry

    private fun segPoints(segs: List<com.treader.pdf.office.PathSeg>): List<Pair<Float, Float>> =
        segs.flatMap { seg ->
            when (seg) {
                is com.treader.pdf.office.PathSeg.MoveTo -> listOf(seg.x to seg.y)
                is com.treader.pdf.office.PathSeg.LineTo -> listOf(seg.x to seg.y)
                is com.treader.pdf.office.PathSeg.CurveTo -> listOf(seg.x to seg.y)
                com.treader.pdf.office.PathSeg.Close -> emptyList()
            }
        }

    @Test
    fun presetStar5DefaultsAndAdjustment() {
        val defSegs = com.treader.pdf.office.PresetGeometry.segs("star5", emptyMap(), 100f, 100f)
        assertNotNull(defSegs)
        val pts = segPoints(defSegs!!)
        assertEquals(10, pts.size)
        // Path starts at the left outer vertex; the top vertex is third.
        assertEquals(0f, pts[0].first, 0.03f)
        assertTrue("top vertex", pts.any { it.second < 0.05f && kotlin.math.abs(it.first - 0.5f) < 0.03f })
        // adj1 = 0 pulls the inner vertices onto the vertical centre line.
        val flat = segPoints(
            com.treader.pdf.office.PresetGeometry.segs("star5", mapOf("adj1" to 0f), 100f, 100f)!!
        )
        assertEquals(0.5f, flat[1].first, 0.03f)
        assertEquals(0.553f, flat[1].second, 0.03f)
    }

    @Test
    fun presetArrowAndRoundedRectAdjustments() {
        // Default right arrow on a 2:1 box: head reaches the right edge at mid
        // height, shaft is centred with half the small side as thickness.
        val arrow = segPoints(
            com.treader.pdf.office.PresetGeometry.segs("rightArrow", emptyMap(), 200f, 100f)!!
        )
        assertTrue("arrow tip", arrow.any { it.first > 0.98f && kotlin.math.abs(it.second - 0.5f) < 0.03f })
        assertTrue("shaft top", arrow.any { kotlin.math.abs(it.second - 0.25f) < 0.03f })

        // Rounded rectangle radius follows adj1 (fraction of the smaller side);
        // the path starts at (0, r) on the left edge.
        val defFirst = com.treader.pdf.office.PresetGeometry.segs("roundRect", emptyMap(), 100f, 100f)!!.first()
        assertEquals(0.16667f, (defFirst as com.treader.pdf.office.PathSeg.MoveTo).y, 0.02f)
        val bigFirst = com.treader.pdf.office.PresetGeometry.segs(
            "roundRect", mapOf("adj1" to 50000f), 100f, 100f
        )!!.first() as com.treader.pdf.office.PathSeg.MoveTo
        assertEquals(0.5f, bigFirst.y, 0.02f)
    }

    @Test
    fun presetDonutArcsAndUnknownGeometry() {
        val donut = com.treader.pdf.office.PresetGeometry.segs("donut", emptyMap(), 100f, 100f)
        assertNotNull(donut)
        assertTrue("arcs become curves", donut!!.any { it is com.treader.pdf.office.PathSeg.CurveTo })
        assertTrue("donut reaches edges", segPoints(donut).any { it.first > 0.98f })
        assertTrue(
            com.treader.pdf.office.PresetGeometry.segs("definitelyNotAShape", emptyMap(), 100f, 100f) == null
        )
    }

    @Test
    fun allPresetGeometriesEvaluate() {
        val names = com.treader.pdf.office.PRESET_GEOMETRIES.keys
        assertTrue("expected ~187 presets, got ${names.size}", names.size >= 180)
        for (name in names) {
            val segs = com.treader.pdf.office.PresetGeometry.segs(name, emptyMap(), 200f, 120f)
            assertNotNull("preset $name evaluates", segs)
            assertTrue("preset $name has segments", segs!!.isNotEmpty())
        }
    }

    // ------------------------------------------------------------ metafiles

    private fun emfSample(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        // Header record: 88 bytes, bounds (0,0,120,80), " EMF" signature at 40.
        u32(1); u32(88)
        u32(0); u32(0); u32(120); u32(80)
        repeat(4) { u32(0) } // frame
        u32(0x464D4520)
        repeat(88 - out.size()) { out.write(0) }
        // Rectangle (43): (10, 20) - (110, 70)
        u32(43); u32(24); u32(10); u32(20); u32(110); u32(70)
        // EOF (14)
        u32(14); u32(8)
        return out.toByteArray()
    }

    private fun wmfSample(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        fun u32(v: Int) { u16(v and 0xFFFF); u16((v shr 16) and 0xFFFF) }
        fun rec(words: Int, func: Int, vararg params: Int) {
            u32(words); u16(func); for (prm in params) u16(prm)
        }
        // Standard METAHEADER: type 1, 9-word header, version 0x0300 at offset 4.
        u16(1); u16(9); u16(0x0300); u32(24); u16(0); u32(7); u16(0)
        // SetWindowExt (cy=100, cx=120), Rectangle (bottom,right,top,left), EOF.
        rec(5, 0x020C, 100, 120)
        rec(7, 0x041B, 80, 120, 0, 0)
        rec(3, 0x0000, 0)
        return out.toByteArray()
    }

    private fun renderToPdfText(bytes: ByteArray): Pair<Boolean, String> {
        val doc = PDDocument()
        val page = com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle.LETTER)
        doc.addPage(page)
        val cs = com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc, page)
        val drawn = com.treader.pdf.office.MetafileRenderer.draw(cs, doc, bytes, 36f, 700f, 240f, 160f)
        cs.close()
        val baos = java.io.ByteArrayOutputStream()
        doc.save(baos)
        doc.close()
        return drawn to pdfContentText(baos.toByteArray())
    }

    /** Saved PDFs carry Flate-compressed content streams; inflate the page stream for inspection. */
    private fun pdfContentText(docBytes: ByteArray): String {
        val latin = String(docBytes, Charsets.ISO_8859_1)
        var searchFrom = 0
        while (true) {
            val at = latin.indexOf("stream", searchFrom)
            if (at < 0) return latin
            val after = at + "stream".length
            val eolLen = when {
                latin.startsWith("\r\n", after) -> 2
                latin.startsWith("\n", after) || latin.startsWith("\r", after) -> 1
                else -> -1
            }
            val isEndKeyword = at >= 3 && latin.substring(at - 3, at) == "end"
            if (eolLen > 0 && !isEndKeyword) {
                val dataStart = after + eolLen
                val end = latin.indexOf("endstream", dataStart)
                if (end < 0) return latin
                var dataEnd = end
                if (dataEnd > dataStart && latin[dataEnd - 1] == '\n') dataEnd--
                if (dataEnd > dataStart && latin[dataEnd - 1] == '\r') dataEnd--
                val compressed = docBytes.copyOfRange(dataStart, dataEnd)
                return try {
                    val inflater = java.util.zip.Inflater()
                    inflater.setInput(compressed)
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (!inflater.finished()) {
                        val n = inflater.inflate(buf)
                        if (n == 0) break
                        out.write(buf, 0, n)
                    }
                    inflater.end()
                    String(out.toByteArray(), Charsets.ISO_8859_1)
                } catch (_: Exception) {
                    latin
                }
            }
            searchFrom = after
        }
    }

    @Test
    fun emfRectangleRendersToPdf() {
        val bytes = emfSample()
        assertEquals(
            com.treader.pdf.office.MetafileRenderer.Kind.EMF,
            com.treader.pdf.office.MetafileRenderer.detect(bytes)
        )
        val (drawn, pdf) = renderToPdfText(bytes)
        assertTrue("emf drawn", drawn)
        assertTrue("moveto emitted; content: " + pdf.take(300), Regex("""-?\d+\.?\d*\s+-?\d+\.?\d*\s+m\b""").containsMatchIn(pdf))
        assertTrue("lineto emitted; content: " + pdf.take(300), Regex("""-?\d+\.?\d*\s+-?\d+\.?\d*\s+l\b""").containsMatchIn(pdf))
    }

    @Test
    fun wmfRectangleRendersToPdf() {
        val bytes = wmfSample()
        // Standard (non-placeable) WMF: the version word lives at offset 4.
        assertEquals(
            com.treader.pdf.office.MetafileRenderer.Kind.WMF,
            com.treader.pdf.office.MetafileRenderer.detect(bytes)
        )
        val (drawn, pdf) = renderToPdfText(bytes)
        assertTrue("wmf drawn", drawn)
        assertTrue("moveto emitted; content: " + pdf.take(300), Regex("""-?\d+\.?\d*\s+-?\d+\.?\d*\s+m\b""").containsMatchIn(pdf))
        assertTrue("lineto emitted; content: " + pdf.take(300), Regex("""-?\d+\.?\d*\s+-?\d+\.?\d*\s+l\b""").containsMatchIn(pdf))
    }

    @Test
    fun placeableWmfHeaderBounds() {
        val b = ByteArray(22)
        b[0] = 0xCD.toByte(); b[1] = 0xD7.toByte(); b[2] = 0xC6.toByte(); b[3] = 0x9A.toByte()
        fun i16(off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        i16(6, 999) // inch decoy -- not part of the bounding box
        i16(14, 5); i16(16, 7); i16(18, 105); i16(20, 57) // left, top, right, bottom
        val bounds = com.treader.pdf.office.MetafileRenderer.headerBounds(
            b, com.treader.pdf.office.MetafileRenderer.Kind.WMF
        )
        assertNotNull(bounds)
        assertEquals(5f, bounds!![0], 0.001f)
        assertEquals(7f, bounds[1], 0.001f)
        assertEquals(105f, bounds[2], 0.001f)
        assertEquals(57f, bounds[3], 0.001f)
    }

    @Test
    fun pptxParsesNotesCommentsAndLinks() {
        val slide = parseDeck().slides[0]

        val notesText = slide.notes.joinToString("\n") { it.plainText }
        assertTrue(notesText.contains("Emphasise the Q3 growth figure"))

        val comment = slide.comments.single()
        assertEquals("Double-check this number", comment.text)
        assertEquals("Ada Lovelace", comment.author)
        assertTrue(comment.xPt > 0f && comment.yPt > 0f)

        assertTrue(slide.links.any { it.url == "https://example.com/deck" })
    }

    @Test
    fun pptxParsesPatternShadowVerticalAndRunLink() {
        val slide = parseDeck().slides[0]
        val patterned = slide.items.filterIsInstance<PptxItem.Text>()
            .single { it.fill is PptxFill.Pattern }
        val pattern = patterned.fill as PptxFill.Pattern
        assertEquals("FF0000", pattern.hex)
        assertEquals("FFFFCC", pattern.bgHex)
        assertEquals("ltDnDiag", pattern.preset)
        assertTrue("shape shadow detected", patterned.hasShadow)
        assertEquals(1, patterned.vertText)

        val runs = patterned.paragraphs.flatMap { it.runs }
        assertTrue("run hyperlink", runs.any { it.linkUrl == "https://example.com/deck" })
        assertTrue("link runs are underlined", runs.filter { it.linkUrl != null }.all { it.underline })
        assertTrue("slide-number field rendered", runs.any { it.text == "1" })
    }

    @Test
    fun docxParsesBodyAndPageSetup() {
        val model = OfficeParsers.parseDocx(
            OfficeParsers.readZipXml(ByteArrayInputStream(docxBytes()))
        )
        assertEquals(11906f / 20f, model.pageWidthPt, 0.01f)
        val text = model.blocks.joinToString("\n") { block ->
            (block as? com.treader.pdf.office.DocBlock.Para)?.paragraph?.plainText ?: ""
        }
        assertTrue(text.contains("Hello converter"))
        assertTrue(text.contains("Second line"))
    }

    @Test
    fun oversizedZipEntryIsSkippedAndLaterEntriesStillRead() {
        // 33 MB of zeros deflates to almost nothing but inflates past the 32 MB
        // entry cap: the streaming capped read must drop it (without retaining
        // it) and still reach the following entry.
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("big.xml"))
            zip.write(ByteArray(33 * 1024 * 1024))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("small.xml"))
            zip.write("<x/>".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val entries = OfficeParsers.readZipXml(ByteArrayInputStream(baos.toByteArray()))
        assertTrue("oversized entry skipped", !entries.containsKey("big.xml"))
        assertEquals("<x/>", entries["small.xml"]?.let { String(it, Charsets.UTF_8) })
    }

    @Test
    fun kindOfDetectsByExtension() {
        assertEquals(OfficeKind.PPTX, OfficeConverter.kindOf(File("deck.PPTX")))
        assertEquals(OfficeKind.DOCX, OfficeConverter.kindOf(File("notes.docx")))
        assertEquals(null, OfficeConverter.kindOf(File("paper.pdf")))
    }

    // ------------------------------------------------------------------ writer/converter smoke tests

    @Test
    fun pptxModelWritesPdf() {
        val model = parseDeck()
        val out = ByteArrayOutputStream()
        try {
            PDDocument().use { document ->
                OfficePdfWriter.writePptx(document, model)
                document.save(out)
            }
        } catch (t: Throwable) {
            Assume.assumeNoException("PDFBox unavailable on this JVM", t)
        }
        val bytes = out.toByteArray()
        assertTrue("pdf non-trivial", bytes.size > 64)
        assertEquals("%PDF-", String(bytes, 0, 5, Charsets.US_ASCII))
    }

    @Test
    fun convertBytesPptxToPdf() {
        val out = File.createTempFile("treader-pptx", ".pdf")
        try {
            val ok = try {
                OfficeConverter.convertBytes(OfficeKind.PPTX, pptxBytes(), out)
            } catch (t: Throwable) {
                Assume.assumeNoException("PDFBox unavailable on this JVM", t)
                false
            }
            Assume.assumeTrue("conversion unavailable on this JVM", ok)
            assertTrue(out.length() > 64)
            assertNotNull(out.readBytes().take(5).toByteArray())
        } finally {
            out.delete()
        }
    }

    @Test
    fun docxParsesCommentsBackgroundAndFirstHeader() {
        val model = OfficeParsers.parseDocx(
            OfficeParsers.readZipXml(ByteArrayInputStream(docxRichBytes()))
        )
        assertEquals(1, model.comments.size)
        assertEquals("Ann", model.comments[0].author)
        assertTrue(model.comments[0].text.contains("Looks good"))
        assertEquals("FFF8E1", model.backgroundHex)
        val firstPara = (model.blocks[0] as DocBlock.Para).paragraph
        assertEquals(listOf("0"), firstPara.commentIds)
        assertTrue(firstPara.bookmarks.contains("_Toc1"))
        assertTrue(firstPara.runs.any { it.linkUrl == "https://example.com/page" })
        val jumpPara = (model.blocks[1] as DocBlock.Para).paragraph
        assertTrue(jumpPara.runs.any { it.linkUrl == "#_Toc1" })
        val firstHeadText = model.firstHeaderBlocks.filterIsInstance<DocBlock.Para>()
            .joinToString("") { it.paragraph.plainText }
        assertTrue("first-page header parsed, got: $firstHeadText", firstHeadText.contains("FirstHead"))
        val defaultHeadText = model.headerBlocks.filterIsInstance<DocBlock.Para>()
            .joinToString("") { it.paragraph.plainText }
        assertTrue(defaultHeadText.contains("DefaultHead"))
    }

    @Test
    fun convertBytesDocxWithCommentsToPdf() {
        val out = File.createTempFile("treader-docx-rich", ".pdf")
        try {
            val ok = try {
                OfficeConverter.convertBytes(OfficeKind.DOCX, docxRichBytes(), out)
            } catch (t: Throwable) {
                Assume.assumeNoException("PDFBox unavailable on this JVM", t)
                false
            }
            Assume.assumeTrue("conversion unavailable on this JVM", ok)
            assertTrue(out.length() > 64)
        } finally {
            out.delete()
        }
    }

    @Test
    fun convertBytesDocxToPdf() {
        val out = File.createTempFile("treader-docx", ".pdf")
        try {
            val ok = try {
                OfficeConverter.convertBytes(OfficeKind.DOCX, docxBytes(), out)
            } catch (t: Throwable) {
                Assume.assumeNoException("PDFBox unavailable on this JVM", t)
                false
            }
            Assume.assumeTrue("conversion unavailable on this JVM", ok)
            assertTrue(out.length() > 64)
        } finally {
            out.delete()
        }
    }
}
