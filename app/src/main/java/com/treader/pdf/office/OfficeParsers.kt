package com.treader.pdf.office

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt

/**
 * Pure-JVM parsers turning DOCX/PPTX (OOXML zip packages) into the models in
 * [OfficeModels]. No Android APIs here: everything runs on plain streams/maps so
 * it is unit-testable.
 *
 * Loading is two-phase for speed: [readZipXml] reads only XML/rels parts (media
 * entries are skipped without being retained), the document is parsed, then
 * [readZipEntries] extracts just the referenced media on a second pass.
 */
object OfficeParsers {

    // ------------------------------------------------------------------ zip

    /** Reads only XML and relationship parts; large media entries are skipped over. */
    fun readZipXml(input: InputStream): Map<String, ByteArray> =
        readZipFiltered(input, { it.endsWith(".xml") || it.endsWith(".rels") })

    /** Reads only the named entries (second pass for referenced media; stops when found). */
    fun readZipEntries(input: InputStream, wanted: Set<String>): Map<String, ByteArray> {
        if (wanted.isEmpty()) return emptyMap()
        return readZipFiltered(input, { it in wanted }, wanted.size)
    }

    private fun readZipFiltered(
        input: InputStream,
        keep: (String) -> Boolean,
        stopAfterFound: Int = -1
    ): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            val buffer = ByteArray(8192)
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory && total <= MAX_TOTAL_BYTES) {
                    if (keep(name)) {
                        // Stream the entry with a hard cap: readBytes() would inflate
                        // the WHOLE entry into memory before any size check ran, so a
                        // zip bomb (tiny archive, multi-GB XML) OOMs before the cap
                        // below could ever reject it. readCapped retains nothing and
                        // returns null once the cap is exceeded; the unread remainder
                        // is skipped by closeEntry()/nextEntry().
                        val cap = minOf(MAX_ENTRY_BYTES.toLong(), MAX_TOTAL_BYTES - total).toInt()
                        val bytes = readCapped(zip, buffer, cap)
                        if (bytes != null) {
                            total += bytes.size
                            out[name] = bytes
                        }
                    } else {
                        while (zip.read(buffer) != -1) { /* discard entry bytes */ }
                    }
                }
                if (stopAfterFound > 0 && out.size >= stopAfterFound) break
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return out
    }

    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 128 * 1024 * 1024

    /** Reads up to [cap] bytes; returns null (retaining nothing) if the entry exceeds it. */
    private fun readCapped(input: InputStream, buffer: ByteArray, cap: Int): ByteArray? {
        if (cap < 0) return null
        val out = java.io.ByteArrayOutputStream(minOf(cap, buffer.size * 4))
        var remaining = cap
        while (true) {
            val n = input.read(buffer)
            if (n == -1) break
            if (n > remaining) return null
            remaining -= n
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ XML helpers

    private val xmlFactory: DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        isExpandEntityReferences = false
    }

    private fun parseXml(bytes: ByteArray): Document {
        val builder = synchronized(xmlFactory) { xmlFactory.newDocumentBuilder() }
        return builder.parse(ByteArrayInputStream(bytes))
    }

    private fun Element.kids(local: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && n.localName == local) out.add(n)
        }
        return out
    }

    private fun Element.kid(local: String): Element? = kids(local).firstOrNull()

    private fun Element.kidsAll(): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element) out.add(n)
        }
        return out
    }

    private fun Element.descendants(local: String): List<Element> {
        val nl = getElementsByTagNameNS("*", local)
        return (0 until nl.length).mapNotNull { nl.item(it) as? Element }
    }

    private fun Element.descendant(local: String): Element? = descendants(local).firstOrNull()

    private fun Element.attr(name: String): String? =
        getAttribute(name).takeIf { it.isNotEmpty() }

    /** Concatenated text of all descendant [local] elements (w:t / a:t). */
    private fun Element.deepText(local: String): String =
        descendants(local).joinToString("") { it.textContent.orEmpty() }

    /** Resolves a relationship target against the source part's directory. */
    private fun resolvePath(baseDir: String, target: String): String {
        val combined = if (target.startsWith("/")) target.trimStart('/') else "$baseDir/$target"
        val parts = ArrayList<String>()
        for (seg in combined.split("/")) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    /** Relationship Id → Target from a .rels part. */
    private fun parseRels(bytes: ByteArray?): Map<String, String> {
        if (bytes == null) return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        val rels = LinkedHashMap<String, String>()
        for (rel in root.kids("Relationship")) {
            val id = rel.attr("Id") ?: continue
            val target = rel.attr("Target") ?: continue
            rels[id] = target
        }
        return rels
    }

    private fun hexToRgb(hex: String?): FloatArray? {
        if (hex == null || hex.length != 6) return null
        val v = hex.toIntOrNull(16) ?: return null
        return floatArrayOf(
            ((v shr 16) and 0xFF) / 255f,
            ((v shr 8) and 0xFF) / 255f,
            (v and 0xFF) / 255f
        )
    }

    private fun rgbToHex(rgb: FloatArray): String =
        rgb.joinToString("") { "%02X".format((it.coerceIn(0f, 1f) * 255f).roundToInt()) }

    // ------------------------------------------------------------------ theme & colours

    private data class OfficeTheme(
        val colors: Map<String, String> = emptyMap(),
        val majorFont: String? = null,
        val minorFont: String? = null,
        val fillStyles: List<StyleFillTemplate> = emptyList(),
        val lineStyles: List<StyleLineTemplate> = emptyList()
    )

    /**
     * A theme format-scheme fill. A solid hex (or gradient stop) of "PHCLR" means
     * "substitute with the shape style reference's colour", with [phMods] applied on top.
     */
    private data class StyleFillTemplate(val fill: PptxFill?, val phMods: List<Pair<String, Float>>)

    private data class StyleLineTemplate(
        val colorHex: String?, // null/"PHCLR" = take the reference colour (with phMods)
        val widthPt: Float,
        val dash: List<Float>,
        val phMods: List<Pair<String, Float>>
    )

    private fun defaultSchemeColors(): Map<String, String> = mapOf(
        "dk1" to "000000", "lt1" to "FFFFFF", "dk2" to "44546A", "lt2" to "E7E6E6",
        "accent1" to "4472C4", "accent2" to "ED7D31", "accent3" to "A5A5A5",
        "accent4" to "FFC000", "accent5" to "5B9BD5", "accent6" to "70AD47",
        "hlink" to "0563C1", "folHlink" to "954F72"
    )

    private fun schemeAlias(key: String): String = when (key) {
        "text1", "tx1" -> "dk1"
        "bg1" -> "lt1"
        "text2", "tx2" -> "dk2"
        "bg2" -> "lt2"
        else -> key
    }

    private fun parseTheme(bytes: ByteArray?): OfficeTheme {
        if (bytes == null) return OfficeTheme(defaultSchemeColors())
        return runCatching {
            val root = parseXml(bytes).documentElement
            val colors = HashMap(defaultSchemeColors())
            val scheme = root.descendants("clrScheme").firstOrNull()
            if (scheme != null) {
                for (kid in scheme.kidsAll()) {
                    val name = kid.localName ?: continue
                    val hex = resolveColorEl(kid.kidsAll().firstOrNull(), null)
                    if (hex != null) colors[name] = hex
                }
            }
            for ((alias, real) in listOf("text1" to "dk1", "bg1" to "lt1", "text2" to "dk2", "bg2" to "lt2")) {
                colors[real]?.let { colors[alias] = it }
            }
            val major = root.descendants("majorFont").firstOrNull()
                ?.kid("latin")?.attr("typeface")
            val minor = root.descendants("minorFont").firstOrNull()
                ?.kid("latin")?.attr("typeface")
            val forStyles = OfficeTheme(colors, major, minor)
            val fillStyles = ArrayList<StyleFillTemplate>()
            root.descendants("fillStyleLst").firstOrNull()?.kidsAll()?.forEach { entry ->
                fillStyles.add(styleFillTemplate(entry, forStyles))
            }
            val lineStyles = ArrayList<StyleLineTemplate>()
            root.descendants("lnStyleLst").firstOrNull()?.kidsAll()?.forEach { entry ->
                lineStyles.add(styleLineTemplate(entry, forStyles))
            }
            OfficeTheme(colors, major, minor, fillStyles, lineStyles)
        }.getOrDefault(OfficeTheme(defaultSchemeColors()))
    }

    private fun colorModsOf(colorEl: Element?): List<Pair<String, Float>> {
        if (colorEl == null) return emptyList()
        val out = ArrayList<Pair<String, Float>>()
        for (kid in colorEl.kidsAll()) {
            val v = kid.attr("val")?.toFloatOrNull()?.div(100000f) ?: continue
            when (kid.localName) {
                "tint", "shade", "lumMod", "lumOff" -> out.add(kid.localName to v)
            }
        }
        return out
    }

    private fun applyColorMods(hex: String, mods: List<Pair<String, Float>>): String {
        var rgb = hexToRgb(hex) ?: return hex
        for ((name, v) in mods) {
            val cur = rgb
            rgb = when (name) {
                "tint" -> FloatArray(3) { i -> cur[i] + (1f - cur[i]) * v }
                "shade" -> FloatArray(3) { i -> cur[i] * v }
                "lumMod" -> FloatArray(3) { i -> cur[i] * v }
                "lumOff" -> FloatArray(3) { i -> cur[i] + v }
                else -> cur
            }
        }
        return rgbToHex(rgb)
    }

    /** Preset dash patterns (a:prstDash) in units of the line width. */
    private fun dashPatternFor(name: String?, widthPt: Float): List<Float> {
        val w = widthPt.coerceAtLeast(0.75f)
        fun m(vararg parts: Float): List<Float> = parts.map { it * w }
        return when (name) {
            "dash" -> m(3f, 3f)
            "dot" -> m(1f, 2f)
            "lgDash" -> m(6f, 3f)
            "dashDot" -> m(3f, 2f, 1f, 2f)
            "lgDashDot" -> m(6f, 2f, 1f, 2f)
            "sysDash" -> m(3f, 1f)
            "sysDot" -> m(1f, 1f)
            "sysDashDot" -> m(3f, 1f, 1f, 1f)
            else -> emptyList()
        }
    }

    private fun styleFillTemplate(entry: Element, theme: OfficeTheme): StyleFillTemplate {
        entry.kid("solidFill")?.let { solid ->
            val scheme = solid.kid("schemeClr")
            if (scheme?.attr("val") == "phClr") {
                return StyleFillTemplate(PptxFill.Solid("PHCLR"), colorModsOf(scheme))
            }
            solidFillColor(solid, theme)?.let { return StyleFillTemplate(PptxFill.Solid(it), emptyList()) }
        }
        entry.kid("gradFill")?.let { grad ->
            val stops = ArrayList<Pair<Float, String>>()
            var phMods: List<Pair<String, Float>> = emptyList()
            val gsKids = grad.kid("gsLst")?.kids("gs") ?: emptyList()
            gsKids.forEachIndexed { index, gs ->
                val pos = gs.attr("pos")?.toFloatOrNull()?.div(100000f)
                    ?: if (gsKids.size > 1) index / (gsKids.size - 1).toFloat() else 0f
                val solid = gs.kid("solidFill")
                val scheme = solid?.kid("schemeClr")
                val hex = if (scheme?.attr("val") == "phClr") {
                    phMods = colorModsOf(scheme)
                    "PHCLR"
                } else {
                    solidFillColor(solid ?: gs, theme) ?: "808080"
                }
                stops.add(pos.coerceIn(0f, 1f) to hex)
            }
            if (stops.isNotEmpty()) {
                val angle = grad.kid("lin")?.attr("ang")?.toFloatOrNull()?.div(60000f) ?: 0f
                val radial = grad.kid("path") != null
                return StyleFillTemplate(PptxFill.Gradient(stops.sortedBy { it.first }, angle, radial), phMods)
            }
        }
        entry.kid("pattFill")?.let { patt ->
            solidFillColor(patt.descendant("solidFill"), theme)?.let {
                return StyleFillTemplate(PptxFill.Solid(it), emptyList())
            }
        }
        if (entry.kid("noFill") != null) return StyleFillTemplate(PptxFill.None, emptyList())
        return StyleFillTemplate(null, emptyList())
    }

    private fun styleLineTemplate(entry: Element, theme: OfficeTheme): StyleLineTemplate {
        val width = entry.attr("w")?.toFloatOrNull()?.div(12700f) ?: 0.75f
        val solid = entry.kid("solidFill")
        val scheme = solid?.kid("schemeClr")
        val dash = dashPatternFor(entry.kid("prstDash")?.attr("val"), width)
        return if (scheme?.attr("val") == "phClr") {
            StyleLineTemplate("PHCLR", width, dash, colorModsOf(scheme))
        } else {
            StyleLineTemplate(solidFillColor(solid, theme), width, dash, emptyList())
        }
    }

    private fun substitutePhFill(template: StyleFillTemplate, phHex: String?): PptxFill? {
        val fill = template.fill ?: return phHex?.let { PptxFill.Solid(it) }
        val resolved = applyColorMods(phHex ?: "808080", template.phMods)
        return when (fill) {
            is PptxFill.Solid -> if (fill.hex == "PHCLR") PptxFill.Solid(resolved) else fill
            is PptxFill.Gradient -> PptxFill.Gradient(
                fill.stops.map { (pos, hex) -> pos to if (hex == "PHCLR") resolved else hex },
                fill.angleDeg,
                fill.radial
            )
            else -> fill
        }
    }

    /**
     * Resolves a shape's <a:style> fill/line references (theme format scheme) — most themed
     * shapes carry their paint only there, so without this they render invisible. Returns
     * (fill, line colour to width to dash); callers fall back to these when spPr has none.
     */
    private fun resolveStyleRefs(
        shapeEl: Element,
        theme: OfficeTheme?
    ): Pair<PptxFill?, Triple<String?, Float, List<Float>>> {
        val none = null to Triple<String?, Float, List<Float>>(null, 0f, emptyList())
        if (theme == null) return none
        val style = shapeEl.kid("style") ?: shapeEl.descendant("style") ?: return none
        var fill: PptxFill? = null
        style.kid("fillRef")?.let { ref ->
            val idx = ref.attr("idx")?.toIntOrNull() ?: 0
            if (idx == 0) {
                fill = PptxFill.None
            } else {
                val phHex = ref.kid("schemeClr")?.let { resolveColorEl(it, theme) }
                val tpl = theme.fillStyles.getOrNull(idx - 1)
                fill = if (tpl != null) substitutePhFill(tpl, phHex) else phHex?.let { PptxFill.Solid(it) }
            }
        }
        var line = Triple<String?, Float, List<Float>>(null, 0f, emptyList())
        style.kid("lnRef")?.let { ref ->
            val idx = ref.attr("idx")?.toIntOrNull() ?: 0
            if (idx > 0) {
                val phHex = ref.kid("schemeClr")?.let { resolveColorEl(it, theme) }
                val tpl = theme.lineStyles.getOrNull(idx - 1)
                if (tpl != null) {
                    val color = when (tpl.colorHex) {
                        "PHCLR" -> applyColorMods(phHex ?: "808080", tpl.phMods)
                        else -> tpl.colorHex ?: phHex
                    }
                    line = Triple(color, tpl.widthPt, tpl.dash)
                } else if (phHex != null) {
                    line = Triple(phHex, 0.75f, emptyList())
                }
            }
        }
        return fill to line
    }

    /** Resolves a DrawingML colour element (srgbClr / sysClr / schemeClr / scrgbClr) to RRGGBB. */
    private fun resolveColorEl(el: Element?, theme: OfficeTheme?): String? {
        if (el == null) return null
        var rgb: FloatArray? = when (el.localName) {
            "srgbClr" -> hexToRgb(el.attr("val"))
            "sysClr" -> hexToRgb(el.attr("lastClr"))
            "scrgbClr" -> floatArrayOf(
                (el.attr("r")?.toFloatOrNull() ?: 0f) / 100000f,
                (el.attr("g")?.toFloatOrNull() ?: 0f) / 100000f,
                (el.attr("b")?.toFloatOrNull() ?: 0f) / 100000f
            )
            "schemeClr" -> {
                val key = schemeAlias(el.attr("val") ?: return null)
                val hex = theme?.colors?.get(key) ?: defaultSchemeColors()[key] ?: return null
                hexToRgb(hex)
            }
            else -> null
        }
        var colours = rgb ?: return null
        for (child in el.kidsAll()) {
            val v = child.attr("val")?.toFloatOrNull()?.div(100000f) ?: continue
            val cur = colours
            colours = when (child.localName) {
                "tint" -> FloatArray(3) { i -> cur[i] + (1f - cur[i]) * v }
                "shade" -> FloatArray(3) { i -> cur[i] * v }
                "lumMod" -> FloatArray(3) { i -> cur[i] * v }
                "lumOff" -> FloatArray(3) { i -> cur[i] + v }
                else -> cur
            }
        }
        rgb = colours
        return rgbToHex(rgb)
    }

    /** Colour of a solidFill element (first colour child), resolved through the theme. */
    private fun solidFillColor(fillEl: Element?, theme: OfficeTheme?): String? {
        if (fillEl == null) return null
        for (kid in fillEl.kidsAll()) {
            when (kid.localName) {
                "srgbClr", "sysClr", "schemeClr", "scrgbClr" -> resolveColorEl(kid, theme)?.let { return it }
            }
        }
        return null
    }

    private fun fontFamilyForType(typeface: String?): String? {
        if (typeface.isNullOrBlank()) return null
        val t = typeface.lowercase()
        return when {
            "mono" in t || "courier" in t || "consolas" in t || "typewriter" in t -> "mono"
            "cambria" in t || "georgia" in t || "times" in t || "garamond" in t ||
                "book" in t && "look" !in t || "serif" in t || "roman" in t -> "serif"
            else -> null
        }
    }

    private fun themeFontFamily(slot: String?, theme: OfficeTheme?): String? {
        if (slot == null) return null
        return fontFamilyForType(
            when {
                slot.startsWith("major") -> theme?.majorFont
                slot.startsWith("minor") -> theme?.minorFont
                else -> null
            }
        )
    }

    // ------------------------------------------------------------------ fills / lines / geometry

    private fun parseFill(
        parent: Element,
        theme: OfficeTheme?,
        resolveMedia: (String) -> String?
    ): PptxFill? {
        parent.kid("solidFill")?.let { solid ->
            solidFillColor(solid, theme)?.let { return PptxFill.Solid(it) }
        }
        parent.kid("gradFill")?.let { grad ->
            val stops = ArrayList<Pair<Float, String>>()
            val gsList = grad.kid("gsLst")
            val gsKids = gsList?.kids("gs") ?: emptyList()
            gsKids.forEachIndexed { index, gs ->
                val pos = gs.attr("pos")?.toFloatOrNull()?.div(100000f)
                    ?: if (gsKids.size > 1) index / (gsKids.size - 1).toFloat() else 0f
                val hex = solidFillColor(gs.kid("solidFill") ?: gs, theme) ?: "808080"
                stops.add(pos.coerceIn(0f, 1f) to hex)
            }
            if (stops.isNotEmpty()) {
                val angle = grad.kid("lin")?.attr("ang")?.toFloatOrNull()?.div(60000f) ?: 0f
                val radial = grad.kid("path") != null
                return PptxFill.Gradient(stops.sortedBy { it.first }, angle, radial)
            }
        }
        parent.kid("blipFill")?.let { blipFill ->
            val embed = blipFill.descendants("blip").firstOrNull()?.attr("r:embed")
            if (embed != null) resolveMedia(embed)?.let { return PptxFill.Picture(it) }
        }
        parent.kid("pattFill")?.let { patt ->
            val fg = solidFillColor(patt.kid("fgClr"), theme)
                ?: solidFillColor(patt.descendant("solidFill"), theme)
            if (fg != null) {
                val bg = solidFillColor(patt.kid("bgClr"), theme) ?: "FFFFFF"
                return PptxFill.Pattern(fg, bg, patt.attr("prst") ?: "")
            }
        }
        if (parent.kid("noFill") != null) return PptxFill.None
        return null
    }

    private fun parseLine(parent: Element, theme: OfficeTheme?): Triple<String?, Float, List<Float>> {
        val ln = parent.kid("ln") ?: return Triple(null, 0f, emptyList())
        if (ln.kid("noFill") != null) return Triple(null, 0f, emptyList())
        val color = solidFillColor(ln.kid("solidFill"), theme)
        val width = ln.attr("w")?.toFloatOrNull()?.div(12700f)
            ?: if (color != null) 0.75f else 0f
        val dash = dashPatternFor(ln.kid("prstDash")?.attr("val"), width)
        return Triple(color, width, dash)
    }

    /**
     * One table-cell edge from tcPr (lnL/lnR/lnT/lnB). Null when the edge element is
     * absent (the table-style default applies); an explicit noFill yields `none`.
     */
    private fun parseCellBorder(tcPr: Element?, kidName: String, theme: OfficeTheme?): TableCellBorder? {
        val ln = tcPr?.kid(kidName) ?: return null
        if (ln.kid("noFill") != null) return TableCellBorder(none = true)
        val hex = solidFillColor(ln.kid("solidFill"), theme)
        val width = ln.attr("w")?.toFloatOrNull()?.div(12700f) ?: 0.5f
        val dash = dashPatternFor(ln.kid("prstDash")?.attr("val"), width)
        return TableCellBorder(
            hex = hex,
            widthPt = width.coerceIn(0.25f, 12f),
            dash = dash
        )
    }

    /** True when the element's effect list carries an outer/inner shadow (a:effectLst). */
    private fun hasShadowEffect(parent: Element?): Boolean {
        if (parent == null) return false
        val effectLst = parent.kid("effectLst") ?: parent.descendant("effectLst") ?: return false
        return effectLst.kid("outerShdw") != null || effectLst.kid("innerShdw") != null
    }

    /** External hyperlink target of an a:hlinkClick child (run/shape properties), resolved via rels. */
    private fun hlinkTarget(el: Element?, rels: Map<String, String>): String? {
        val click = el?.kid("hlinkClick") ?: return null
        val rid = click.attr("r:id") ?: return null
        val target = rels[rid] ?: return null
        // Internal slide jumps become "#slide:<part>" here; parsePptx resolves them to
        // page indices once the slide order is known. External targets pass through.
        return if (click.attr("action") == "ppaction://hlinksldjump") "#slide:$target" else target
    }

    private fun parseGeometry(parent: Element): Pair<String, List<PathSeg>> {
        parent.kid("custGeom")?.let { cust ->
            val path = cust.kid("pathLst")?.kid("path")
            val segs = parseCustPath(path)
            if (segs.isNotEmpty()) return "cust" to segs
        }
        val prst = parent.kid("prstGeom")?.attr("prst") ?: "rect"
        return prst to emptyList()
    }

    /**
     * Preset-geometry adjustments from the shape's prstGeom/avLst: guide name to
     * the raw value as written (only plain `val N` formulas are taken; anything
     * else falls back to the preset's own default in the evaluator).
     */
    private fun presetAdjs(parent: Element?): Map<String, Float> {
        val avLst = parent?.kid("prstGeom")?.kid("avLst") ?: return emptyMap()
        val out = LinkedHashMap<String, Float>()
        for (gd in avLst.kids("gd")) {
            val name = gd.attr("name") ?: continue
            val fmla = gd.attr("fmla")?.trim() ?: continue
            val v = fmla.removePrefix("val ").trim().toFloatOrNull() ?: continue
            out[name] = v
        }
        return out
    }

    private fun parseCustPath(path: Element?): List<PathSeg> {
        if (path == null) return emptyList()
        val pw = path.attr("w")?.toDoubleOrNull() ?: 0.0
        val ph = path.attr("h")?.toDoubleOrNull() ?: 0.0
        fun nx(v: Double): Float = if (pw > 0) (v / pw).toFloat() else v.toFloat()
        fun ny(v: Double): Float = if (ph > 0) (v / ph).toFloat() else v.toFloat()
        fun pt(el: Element): Pair<Float, Float> =
            nx(el.attr("x")?.toDoubleOrNull() ?: 0.0) to ny(el.attr("y")?.toDoubleOrNull() ?: 0.0)
        val out = ArrayList<PathSeg>()
        for (cmd in path.kidsAll()) {
            when (cmd.localName) {
                "moveTo" -> cmd.kid("pt")?.let { val (x, y) = pt(it); out.add(PathSeg.MoveTo(x, y)) }
                "lnTo" -> cmd.kid("pt")?.let { val (x, y) = pt(it); out.add(PathSeg.LineTo(x, y)) }
                "cubicBezTo" -> {
                    val pts = cmd.kids("pt").map(::pt)
                    if (pts.size >= 3) {
                        out.add(PathSeg.CurveTo(pts[0].first, pts[0].second, pts[1].first, pts[1].second, pts[2].first, pts[2].second))
                    }
                }
                "arcTo" -> cmd.kid("pt")?.let { val (x, y) = pt(it); out.add(PathSeg.LineTo(x, y)) }
                "close" -> out.add(PathSeg.Close)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ charts & diagrams (shared)

    private fun parseChartPart(bytes: ByteArray, theme: OfficeTheme?): OfficeChart {
        return runCatching {
            val root = parseXml(bytes).documentElement
            val chartEl = root.descendant("chart") ?: return@runCatching OfficeChart()
            val typeNames = setOf(
                "barChart", "lineChart", "areaChart", "pieChart",
                "doughnutChart", "scatterChart", "bubbleChart", "radarChart"
            )
            val typeEl = chartEl.kidsAll().firstOrNull { it.localName in typeNames }
                ?: return@runCatching OfficeChart()
            val type = when (typeEl.localName) {
                "barChart" -> if (typeEl.kid("barDir")?.attr("val") == "bar") ChartType.BAR else ChartType.COLUMN
                "lineChart" -> ChartType.LINE
                "areaChart" -> ChartType.AREA
                "pieChart" -> ChartType.PIE
                "doughnutChart" -> ChartType.DOUGHNUT
                "scatterChart" -> ChartType.SCATTER
                else -> ChartType.COLUMN
            }
            val title = chartEl.kid("title")?.descendants("t")
                ?.joinToString("") { it.textContent.orEmpty() }?.trim()?.takeIf { it.isNotEmpty() }
            fun cacheVals(container: Element?): List<String> =
                container?.descendants("v")?.map { it.textContent.trim() } ?: emptyList()
            val series = typeEl.kids("ser").map { ser ->
                val tx = ser.kid("tx")
                val name = cacheVals(tx).firstOrNull()
                    ?: tx?.descendants("t")?.joinToString("") { it.textContent.orEmpty() }?.trim()
                    ?: ""
                val cats = cacheVals(ser.kid("cat"))
                var vals = cacheVals(ser.kid("val")).mapNotNull { it.toDoubleOrNull() }
                val xs = cacheVals(ser.kid("xVal")).mapNotNull { it.toDoubleOrNull() }
                if (vals.isEmpty()) {
                    vals = cacheVals(ser.kid("yVal")).mapNotNull { it.toDoubleOrNull() }
                }
                val color = ser.kid("spPr")?.kid("solidFill")?.let { solidFillColor(it, theme) }
                ChartSeries(
                    name = name,
                    values = vals,
                    categories = cats,
                    xs = if (type == ChartType.SCATTER) xs else emptyList(),
                    colorHex = color
                )
            }.filter { it.values.isNotEmpty() || it.xs.isNotEmpty() }
            val categories = series.firstOrNull { it.categories.isNotEmpty() }?.categories ?: emptyList()
            OfficeChart(type, title, categories, series)
        }.getOrDefault(OfficeChart())
    }

    private fun parseDiagramData(bytes: ByteArray?): List<String> {
        if (bytes == null) return emptyList()
        return runCatching {
            val root = parseXml(bytes).documentElement
            val textById = LinkedHashMap<String, String>()
            for (pt in root.descendants("pt")) {
                val id = pt.attr("modelId") ?: continue
                val text = pt.descendants("t")
                    .joinToString("") { it.textContent.orEmpty() }
                    .trim()
                if (text.isEmpty() || text.length > 300) continue
                textById[id] = text
            }
            if (textById.isEmpty()) return@runCatching emptyList()
            // dgm:cxn type="parOf" edges (parent -> child) give the SmartArt hierarchy.
            val children = HashMap<String, MutableList<String>>()
            val hasParent = HashSet<String>()
            for (cxn in root.descendants("cxn")) {
                if (cxn.attr("type") != "parOf") continue
                val src = cxn.attr("srcModelId") ?: continue
                val dst = cxn.attr("destModelId") ?: continue
                if (src in textById && dst in textById) {
                    children.getOrPut(src) { ArrayList() }.add(dst)
                    hasParent.add(dst)
                }
            }
            val out = ArrayList<String>()
            val visited = HashSet<String>()
            fun dfs(id: String, depth: Int) {
                if (!visited.add(id)) return
                val text = textById[id] ?: return
                out.add("\u2014 ".repeat(depth) + text)
                children[id]?.forEach { dfs(it, depth + 1) }
            }
            textById.keys.filter { it !in hasParent }.forEach { dfs(it, 0) }
            textById.keys.forEach { if (it !in visited) dfs(it, 0) }
            out
        }.getOrDefault(emptyList())
    }

    // ------------------------------------------------------------------ DOCX

    private data class DocxRunDefaults(
        val sizePt: Float? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val colorHex: String? = null,
        val fontFamily: String? = null,
        val underline: Boolean? = null,
        val strike: Boolean? = null
    )

    private data class DocxParaDefaults(
        val run: DocxRunDefaults = DocxRunDefaults(),
        val headingLevel: Int = 0,
        val align: Int? = null,
        val spaceBeforePt: Float? = null,
        val spaceAfterPt: Float? = null,
        val lineSpacing: Float? = null,
        val leftIndentPt: Float? = null,
        val numId: String? = null,
        val ilvl: String? = null
    )

    private data class DocxStyleInfo(
        val name: String,
        val basedOn: String?,
        val pPr: Element?,
        val rPr: Element?
    )

    private data class DocxCtx(
        val entries: Map<String, ByteArray>,
        val theme: OfficeTheme,
        val styleNames: Map<String, String>,
        val styles: Map<String, DocxStyleInfo>,
        val defaults: DocxParaDefaults,
        val numbering: Map<Pair<String, String>, Pair<String, String>>,
        val footnotes: Map<String, String> = emptyMap(),
        /** Comment ids whose w:commentRange is currently open (ranges can span paragraphs). */
        val activeCommentRanges: MutableSet<String> = mutableSetOf()
    )

    private fun normalizePercent(v: Float): Float = when {
        v > 1000f -> v / 100000f
        v > 1f -> v / 1000f
        else -> v
    }

    private fun wordFlag(el: Element?, name: String): Boolean? {
        val e = el?.kid(name) ?: return null
        val v = e.attr("w:val") ?: return true
        return !(v == "0" || v.equals("false", true) || v.equals("off", true) || v.equals("none", true))
    }

    private fun extractRunDefaults(rPr: Element?, theme: OfficeTheme?): DocxRunDefaults {
        if (rPr == null) return DocxRunDefaults()
        val size = rPr.kid("sz")?.attr("w:val")?.toFloatOrNull()?.div(2f)
        var color: String? = null
        rPr.kid("color")?.let { colorEl ->
            val themeName = colorEl.attr("w:themeColor")
            val baseHex = if (themeName != null) {
                theme?.colors?.get(schemeAlias(themeName)) ?: defaultSchemeColors()[schemeAlias(themeName)]
            } else {
                colorEl.attr("w:val")?.takeIf { it.length == 6 && hexToRgb(it) != null }
            }
            val base = baseHex?.let(::hexToRgb)
            if (base != null) {
                var rgb: FloatArray = base
                colorEl.attr("w:tint")?.toFloatOrNull()?.let { raw ->
                    val t = normalizePercent(raw)
                    val cur = rgb
                    rgb = FloatArray(3) { i -> cur[i] + (1f - cur[i]) * t }
                }
                colorEl.attr("w:shade")?.toFloatOrNull()?.let { raw ->
                    val s = normalizePercent(raw)
                    val cur = rgb
                    rgb = FloatArray(3) { i -> cur[i] * s }
                }
                color = rgbToHex(rgb)
            }
        }
        val fonts = rPr.kid("rFonts")
        val family = themeFontFamily(fonts?.attr("w:asciiTheme"), theme)
            ?: fontFamilyForType(fonts?.attr("w:ascii") ?: fonts?.attr("w:hAnsi"))
        val underline = rPr.kid("u")?.let { it.attr("w:val") != "none" }
        return DocxRunDefaults(
            sizePt = size,
            bold = wordFlag(rPr, "b"),
            italic = wordFlag(rPr, "i"),
            colorHex = color,
            fontFamily = family,
            underline = underline,
            strike = wordFlag(rPr, "strike")
        )
    }

    private fun mergeRun(base: DocxRunDefaults, overlay: DocxRunDefaults): DocxRunDefaults =
        DocxRunDefaults(
            sizePt = overlay.sizePt ?: base.sizePt,
            bold = overlay.bold ?: base.bold,
            italic = overlay.italic ?: base.italic,
            colorHex = overlay.colorHex ?: base.colorHex,
            fontFamily = overlay.fontFamily ?: base.fontFamily,
            underline = overlay.underline ?: base.underline,
            strike = overlay.strike ?: base.strike
        )

    private fun headingLevelForStyleName(name: String): Int = when {
        name.contains("heading 1", true) -> 1
        name.contains("heading 2", true) -> 2
        name.contains("heading 3", true) -> 3
        name.contains("title", true) -> 9
        else -> 0
    }

    private fun extractParaDefaults(
        pPr: Element?,
        rPr: Element?,
        theme: OfficeTheme?,
        base: DocxParaDefaults
    ): DocxParaDefaults {
        if (pPr == null && rPr == null) return base
        var align = base.align
        var before = base.spaceBeforePt
        var after = base.spaceAfterPt
        var line = base.lineSpacing
        var indent = base.leftIndentPt
        var numId = base.numId
        var ilvl = base.ilvl
        pPr?.kid("jc")?.attr("w:val")?.let { v ->
            align = when (v) {
                "center" -> 1
                "right", "end" -> 2
                "both", "distribute" -> 3
                else -> 0
            }
        }
        val spacing = pPr?.kid("spacing")
        spacing?.attr("w:before")?.toFloatOrNull()?.let { before = it / 20f }
        spacing?.attr("w:after")?.toFloatOrNull()?.let { after = it / 20f }
        spacing?.attr("w:line")?.toFloatOrNull()?.let { raw ->
            val rule = spacing.attr("w:lineRule")
            line = if (rule == "atLeast" || rule == "exact") raw / 20f / 12f else raw / 240f
        }
        pPr?.kid("ind")?.attr("w:left")?.toFloatOrNull()?.let { indent = it / 20f }
        val numPr = pPr?.kid("numPr")
        numPr?.kid("numId")?.attr("w:val")?.let { numId = it }
        numPr?.kid("ilvl")?.attr("w:val")?.let { ilvl = it }
        return base.copy(
            run = mergeRun(base.run, extractRunDefaults(rPr, theme)),
            align = align,
            spaceBeforePt = before,
            spaceAfterPt = after,
            lineSpacing = line,
            leftIndentPt = indent,
            numId = numId,
            ilvl = ilvl
        )
    }

    private fun styleChain(styleId: String, styles: Map<String, DocxStyleInfo>): List<DocxStyleInfo> {
        val chain = ArrayList<DocxStyleInfo>()
        val seen = HashSet<String>()
        var cur: String? = styleId
        while (cur != null && seen.add(cur)) {
            val info = styles[cur] ?: break
            chain.add(info)
            cur = info.basedOn
        }
        return chain
    }

    private fun resolveParaDefaults(styleId: String, ctx: DocxCtx): DocxParaDefaults {
        if (styleId.isBlank()) return ctx.defaults
        var result = ctx.defaults
        for (info in styleChain(styleId, ctx.styles).asReversed()) {
            result = extractParaDefaults(info.pPr, info.rPr, ctx.theme, result)
            val hl = headingLevelForStyleName(info.name)
            if (hl != 0) result = result.copy(headingLevel = hl)
        }
        return result
    }

    private fun resolveRunDefaults(styleId: String, ctx: DocxCtx): DocxRunDefaults {
        var result = ctx.defaults.run
        for (info in styleChain(styleId, ctx.styles).asReversed()) {
            result = mergeRun(result, extractRunDefaults(info.rPr, ctx.theme))
        }
        return result
    }

    private fun parseDocxStylesFull(
        bytes: ByteArray?,
        theme: OfficeTheme
    ): Triple<Map<String, String>, Map<String, DocxStyleInfo>, DocxParaDefaults> {
        if (bytes == null) return Triple(emptyMap(), emptyMap(), DocxParaDefaults())
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull()
            ?: return Triple(emptyMap(), emptyMap(), DocxParaDefaults())
        val names = HashMap<String, String>()
        val infos = HashMap<String, DocxStyleInfo>()
        for (style in root.kids("style")) {
            val id = style.attr("w:styleId") ?: continue
            val name = style.kid("name")?.attr("w:val") ?: continue
            names[id] = name
            infos[id] = DocxStyleInfo(
                name = name,
                basedOn = style.kid("basedOn")?.attr("w:val"),
                pPr = style.kid("pPr"),
                rPr = style.kid("rPr")
            )
        }
        val docDefaultsEl = root.kid("docDefaults")
        val defPPr = docDefaultsEl?.kid("pPrDefault")?.kid("pPr")
        val defRPr = docDefaultsEl?.kid("rPrDefault")?.kid("rPr")
        val defaults = extractParaDefaults(defPPr, defRPr, theme, DocxParaDefaults())
        return Triple(names, infos, defaults)
    }

    private fun parseDocxNumberingFull(bytes: ByteArray?): Map<Pair<String, String>, Pair<String, String>> {
        if (bytes == null) return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        // (numFmt, suffix after the last %n placeholder in lvlText, e.g. "." or ")")
        val abstractFmt = HashMap<Pair<String, String>, Pair<String, String>>()
        for (abs in root.kids("abstractNum")) {
            val absId = abs.attr("w:abstractNumId") ?: continue
            for (lvl in abs.kids("lvl")) {
                val ilvl = lvl.attr("w:ilvl") ?: "0"
                val fmt = lvl.kid("numFmt")?.attr("w:val") ?: continue
                val lvlText = lvl.kid("lvlText")?.attr("w:val").orEmpty()
                val tail = lvlText.substringAfterLast('%', "").trimStart('1', '2', '3', '4', '5', '6', '7', '8', '9')
                val suffix = tail.ifEmpty { "." }
                abstractFmt[absId to ilvl] = fmt to suffix
            }
        }
        val out = HashMap<Pair<String, String>, Pair<String, String>>()
        for (num in root.kids("num")) {
            val numId = num.attr("w:numId") ?: continue
            val absId = num.kid("abstractNumId")?.attr("w:val") ?: continue
            for ((key, value) in abstractFmt) {
                if (key.first == absId) out[numId to key.second] = value
            }
        }
        return out
    }

    private fun parseNotes(
        bytes: ByteArray?,
        relsBytes: ByteArray?,
        partLocal: String,
        ctx: DocxCtx
    ): Map<String, String> {
        if (bytes == null) return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        val rels = parseRels(relsBytes)
        val out = HashMap<String, String>()
        val noteTag = if (partLocal == "footnotes") "footnote" else "endnote"
        for (note in root.kids(noteTag)) {
            val id = note.attr("w:id") ?: continue
            val type = note.attr("w:type")
            if (type == "separator" || type == "continuationSeparator" || type == "continuationNotice") continue
            val texts = ArrayList<String>()
            for (p in note.kids("p")) {
                val result = parseDocxParagraph(p, ctx, rels, "word")
                val text = result.segments.filterIsInstance<DocSegment.Text>()
                    .joinToString(" ") { it.paragraph.plainText }
                    .trim()
                if (text.isNotBlank()) texts.add(text)
            }
            if (texts.isNotEmpty()) out[id] = texts.joinToString(" ")
        }
        return out
    }

    /** Reviewer comments (word/comments.xml): author/date plus plain text per comment. */
    private fun parseComments(bytes: ByteArray?, ctx: DocxCtx): List<DocComment> {
        if (bytes == null) return emptyList()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyList()
        val out = ArrayList<DocComment>()
        for (comment in root.kids("comment")) {
            val id = comment.attr("w:id") ?: continue
            val texts = ArrayList<String>()
            for (p in comment.kids("p")) {
                val result = parseDocxParagraph(p, ctx, emptyMap(), "word")
                val text = result.segments.filterIsInstance<DocSegment.Text>()
                    .joinToString(" ") { it.paragraph.plainText }.trim()
                if (text.isNotBlank()) texts.add(text)
            }
            out.add(
                DocComment(
                    id = id,
                    author = comment.attr("w:author").orEmpty(),
                    date = comment.attr("w:date").orEmpty(),
                    text = texts.joinToString(" ")
                )
            )
        }
        return out
    }

    fun parseDocx(entries: Map<String, ByteArray>): DocxModel {
        val docBytes = entries["word/document.xml"] ?: error("word/document.xml missing")
        val document = parseXml(docBytes)
        val body = document.documentElement.descendants("body").firstOrNull() ?: error("w:body missing")
        val rels = parseRels(entries["word/_rels/document.xml.rels"])
        val theme = parseTheme(entries["word/theme/theme1.xml"])
        val (styleNames, styleInfos, docDefaults) = parseDocxStylesFull(entries["word/styles.xml"], theme)
        val numbering = parseDocxNumberingFull(entries["word/numbering.xml"])

        var ctx = DocxCtx(entries, theme, styleNames, styleInfos, docDefaults, numbering)
        val footnotes = parseNotes(
            entries["word/footnotes.xml"], entries["word/_rels/footnotes.xml.rels"], "footnotes", ctx
        ).mapKeys { "n:" + it.key }
        val endnotes = parseNotes(
            entries["word/endnotes.xml"], entries["word/_rels/endnotes.xml.rels"], "endnotes", ctx
        ).mapKeys { "e:" + it.key }
        ctx = ctx.copy(footnotes = footnotes + endnotes)
        val comments = parseComments(entries["word/comments.xml"], ctx)
        val backgroundHex = document.documentElement.kid("background")
            ?.attr("w:color")?.takeIf { it.length == 6 }

        var pageW = 612f
        var pageH = 792f
        var mL = 72f; var mR = 72f; var mT = 72f; var mB = 72f
        var headerDist = 36f
        var footerDist = 36f
        val blocks = ArrayList<DocBlock>()
        var sectPr: Element? = null

        for (child in body.kidsAll()) {
            when (child.localName) {
                "p" -> appendDocxParagraph(child, ctx, rels, "word", blocks)
                "tbl" -> parseDocxTable(child, ctx, rels, "word")?.let(blocks::add)
                "sectPr" -> sectPr = child
            }
        }
        // Fall back to the sectPr inside the last paragraph's properties if needed.
        if (sectPr == null) {
            sectPr = body.descendants("sectPr").firstOrNull()
        }
        var titlePg = false
        sectPr?.let { sect ->
            titlePg = sect.kid("titlePg") != null
            sect.kid("pgSz")?.let {
                it.attr("w:w")?.toFloatOrNull()?.let { v -> pageW = v / 20f }
                it.attr("w:h")?.toFloatOrNull()?.let { v -> pageH = v / 20f }
            }
            sect.kid("pgMar")?.let { mar ->
                mar.attr("w:left")?.toFloatOrNull()?.let { mL = it / 20f }
                mar.attr("w:right")?.toFloatOrNull()?.let { mR = it / 20f }
                mar.attr("w:top")?.toFloatOrNull()?.let { mT = it / 20f }
                mar.attr("w:bottom")?.toFloatOrNull()?.let { mB = it / 20f }
                mar.attr("w:header")?.toFloatOrNull()?.let { headerDist = it / 20f }
                mar.attr("w:footer")?.toFloatOrNull()?.let { footerDist = it / 20f }
            }
        }

        fun partBlocks(kind: String, first: Boolean = false): List<DocBlock> {
            val refs = sectPr?.kids(kind + "Reference").orEmpty()
            val ref = if (first) {
                refs.firstOrNull { it.attr("w:type") == "first" }
            } else {
                refs.firstOrNull { it.attr("w:type") != "first" } ?: refs.firstOrNull()
            } ?: return emptyList()
            val rid = ref.attr("r:id") ?: return emptyList()
            val target = rels[rid] ?: return emptyList()
            val partPath = resolvePath("word", target)
            val bytes = entries[partPath] ?: return emptyList()
            val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyList()
            val partDir = partPath.substringBeforeLast('/')
            val partRelsFile = partDir + "/_rels/" + partPath.substringAfterLast('/') + ".rels"
            val partRels = parseRels(entries[partRelsFile])
            val out = ArrayList<DocBlock>()
            for (child in root.kidsAll()) {
                when (child.localName) {
                    "p" -> appendDocxParagraph(child, ctx, partRels, partDir, out)
                    "tbl" -> parseDocxTable(child, ctx, partRels, partDir)?.let(out::add)
                }
            }
            return out
        }

        val headerBlocks = partBlocks("header")
        val footerBlocks = partBlocks("footer")
        val media = entries.filterKeys { it.startsWith("word/media/") }
        return DocxModel(
            pageW, pageH, mL, mR, mT, mB, blocks, media,
            headerBlocks = headerBlocks,
            footerBlocks = footerBlocks,
            headerDistancePt = headerDist,
            footerDistancePt = footerDist,
            firstHeaderBlocks = if (titlePg) partBlocks("header", first = true) else emptyList(),
            firstFooterBlocks = if (titlePg) partBlocks("footer", first = true) else emptyList(),
            comments = comments,
            backgroundHex = backgroundHex
        )
    }

    private sealed interface DocSegment {
        data class Text(val paragraph: DocParagraph) : DocSegment
        data class Image(val image: DocBlock.Image) : DocSegment
        data class ShapeBlock(val shape: DocBlock.Shape) : DocSegment
        data class ChartBlock(val chart: DocBlock.ChartBlock) : DocSegment
        data class DiagramBlock(val diagram: DocBlock.DiagramBlock) : DocSegment
        data class Placeholder(val placeholder: DocBlock.Placeholder) : DocSegment
        data class TableBlock(val table: DocBlock.Table) : DocSegment
        data object PageBreak : DocSegment
    }

    private class DocxParaResult(val segments: List<DocSegment>)

    private fun appendDocxParagraph(
        p: Element,
        ctx: DocxCtx,
        rels: Map<String, String>,
        baseDir: String,
        out: MutableList<DocBlock>
    ) {
        val result = parseDocxParagraph(p, ctx, rels, baseDir)
        for (segment in result.segments) {
            when (segment) {
                is DocSegment.Text -> if (segment.paragraph.runs.isNotEmpty() || out.isEmpty()) {
                    out.add(DocBlock.Para(segment.paragraph))
                }
                is DocSegment.Image -> out.add(segment.image)
                is DocSegment.ShapeBlock -> out.add(segment.shape)
                is DocSegment.ChartBlock -> out.add(segment.chart)
                is DocSegment.DiagramBlock -> out.add(segment.diagram)
                is DocSegment.Placeholder -> out.add(segment.placeholder)
                is DocSegment.TableBlock -> out.add(segment.table)
                DocSegment.PageBreak -> out.add(DocBlock.PageBreak)
            }
        }
    }

    private fun drawingExtentPt(el: Element): Pair<Float, Float>? {
        el.descendants("extent").firstOrNull()?.let { ext ->
            val cx = ext.attr("cx")?.toDoubleOrNull()
            val cy = ext.attr("cy")?.toDoubleOrNull()
            if (cx != null && cy != null && cx > 0 && cy > 0) {
                return (cx / 12700.0).toFloat() to (cy / 12700.0).toFloat()
            }
        }
        el.descendants("ext").firstOrNull()?.let { ext ->
            val cx = ext.attr("cx")?.toDoubleOrNull()
            val cy = ext.attr("cy")?.toDoubleOrNull()
            if (cx != null && cy != null && cx > 0 && cy > 0) {
                return (cx / 12700.0).toFloat() to (cy / 12700.0).toFloat()
            }
        }
        return null
    }

    /** Paragraphs from a DrawingML text body (a:p/a:r/a:t), used for DOCX shapes. */
    private fun parseDrawingTextParagraphs(txBody: Element, theme: OfficeTheme?): List<DocParagraph> {
        val out = ArrayList<DocParagraph>()
        for (p in txBody.kids("p")) {
            val pPr = p.kid("pPr")
            val align = when (pPr?.attr("algn")) {
                "ctr" -> 1
                "r" -> 2
                "just" -> 3
                else -> 0
            }
            val runs = ArrayList<StyleRun>()
            for (child in p.kidsAll()) {
                when (child.localName) {
                    "r" -> {
                        val rPr = child.kid("rPr")
                        val text = child.kid("t")?.textContent.orEmpty()
                        if (text.isEmpty()) continue
                        val fill = rPr?.kid("solidFill")?.let { solidFillColor(it, theme) }
                        runs.add(
                            StyleRun(
                                text = text,
                                bold = rPr?.attr("b") == "1",
                                italic = rPr?.attr("i") == "1",
                                sizePt = rPr?.attr("sz")?.toFloatOrNull()?.div(100f) ?: 0f,
                                colorHex = fill,
                                underline = rPr?.attr("u") != null && rPr?.attr("u") != "none",
                                strike = rPr?.attr("strike") != null && rPr.attr("strike") != "noStrike",
                                fontFamily = fontFamilyForType(rPr?.kid("latin")?.attr("typeface")),
                                charSpacingPt = rPr?.attr("spc")?.toFloatOrNull()?.div(100f) ?: 0f
                            )
                        )
                    }
                    "br" -> runs.add(StyleRun("\n"))
                    "fld" -> child.kid("t")?.textContent.orEmpty()
                        .takeIf { it.isNotEmpty() }?.let { runs.add(StyleRun(it)) }
                    "oMath", "m" -> collectMathText(child)
                        .takeIf { it.isNotBlank() }?.let { runs.add(StyleRun(it, italic = true)) }
                }
            }
            if (runs.isNotEmpty()) {
                out.add(DocParagraph(runs = runs, align = align, level = pPr?.attr("lvl")?.toIntOrNull() ?: 0))
            }
        }
        return out
    }

    /** Anchored drawings (wp:anchor with square/tight wrap) float beside the text: 1=left, 2=right. */
    private fun docxFloatSide(el: Element): Int {
        val anchor = el.descendant("anchor") ?: return 0
        val wraps = anchor.kidsAll().any {
            it.localName == "wrapSquare" || it.localName == "wrapTight" || it.localName == "wrapThrough"
        }
        if (!wraps) return 0
        val posH = anchor.kid("positionH")
        return when (posH?.kid("align")?.textContent?.trim()) {
            "left" -> 1
            "right" -> 2
            "center" -> 0
            else -> {
                val off = posH?.kid("posOffset")?.textContent?.trim()?.toDoubleOrNull()?.let(::emuToPt)
                when {
                    off == null -> 0
                    off < 72f -> 1
                    off > 360f -> 2
                    else -> 0
                }
            }
        }
    }

    /** DrawingML source crop (a:srcRect) as [left, top, right, bottom] fractions, or null. */
    private fun docxCropOf(el: Element): FloatArray? {
        val srcRect = el.descendants("srcRect").firstOrNull() ?: return null
        fun part(name: String): Float =
            srcRect.attr(name)?.toFloatOrNull()?.div(100000f)?.coerceIn(0f, 0.95f) ?: 0f
        return floatArrayOf(part("l"), part("t"), part("r"), part("b"))
    }

    private fun parseDocxDrawing(
        el: Element,
        ctx: DocxCtx,
        rels: Map<String, String>,
        baseDir: String
    ): List<DocSegment> {
        val ext = drawingExtentPt(el)
        val widthPt = ext?.first
        val heightPt = ext?.second
        val floatSide = docxFloatSide(el)
        val crop = docxCropOf(el)
        fun resolveMedia(rid: String): String? = rels[rid]?.let { resolvePath(baseDir, it) }

        // SmartArt diagram (data part referenced from the drawingML).
        val relIds = el.descendant("relIds")
        val dmRid = relIds?.attr("r:dm")
        if (dmRid != null) {
            val path = resolveMedia(dmRid)
            val items = parseDiagramData(path?.let { ctx.entries[it] })
            if (items.isNotEmpty()) {
                return listOf(DocSegment.DiagramBlock(DocBlock.DiagramBlock(items, widthPt, heightPt)))
            }
        }
        // Native chart.
        val chartEl = el.descendants("chart").firstOrNull { it.attr("r:id") != null }
        if (chartEl != null) {
            val rid = chartEl.attr("r:id")
            val path = rid?.let { resolveMedia(it) }
            val chart = path?.let { ctx.entries[it] }?.let { parseChartPart(it, ctx.theme) }
            if (chart != null && (chart.series.isNotEmpty() || chart.title != null)) {
                return listOf(DocSegment.ChartBlock(DocBlock.ChartBlock(chart, widthPt, heightPt)))
            }
        }
        // OLE embedded object without a usable preview.
        if (el.descendants("OLEObject").isNotEmpty()) {
            return listOf(
                DocSegment.Placeholder(DocBlock.Placeholder("Embedded object", widthPt, heightPt))
            )
        }
        // Text boxes (WordprocessingML and DrawingML) and VML text boxes.
        val txbxContents = el.descendants("txbxContent")
        val vmlTextboxes = el.descendants("textbox")
        if (txbxContents.isNotEmpty() || vmlTextboxes.isNotEmpty()) {
            val paras = ArrayList<DocParagraph>()
            for (box in txbxContents) {
                for (p in box.kids("p")) {
                    val result = parseDocxParagraph(p, ctx, rels, baseDir)
                    for (seg in result.segments) {
                        if (seg is DocSegment.Text) paras.add(seg.paragraph)
                    }
                }
            }
            for (box in vmlTextboxes) {
                for (p in box.kids("p")) {
                    val result = parseDocxParagraph(p, ctx, rels, baseDir)
                    for (seg in result.segments) {
                        if (seg is DocSegment.Text) paras.add(seg.paragraph)
                    }
                }
            }
            if (paras.isNotEmpty()) {
                val spPr = el.descendant("spPr")
                var fill = spPr?.let { parseFill(it, ctx.theme) { resolveMedia(it) ?: "" } }
                var (lineHex, lineW, lineDash) = spPr?.let { parseLine(it, ctx.theme) }
                    ?: Triple(null, 0f, emptyList<Float>())
                if (fill == null || lineHex == null) {
                    val (styleFill, styleLine) = resolveStyleRefs(el, ctx.theme)
                    if (fill == null) fill = styleFill
                    if (lineHex == null) {
                        lineHex = styleLine.first; lineW = styleLine.second; lineDash = styleLine.third
                    }
                }
                val (geometry, pathSegs) = spPr?.let { parseGeometry(it) } ?: ("rect" to emptyList())
                return listOf(
                    DocSegment.ShapeBlock(
                        DocBlock.Shape(widthPt, heightPt, geometry, pathSegs, fill, lineHex, lineW, paras, lineDash, floatSide, hasShadow = hasShadowEffect(spPr))
                    )
                )
            }
        }
        // DrawingML shape text (a:txBody inside a shape).
        val txBodies = el.descendants("txBody")
        if (txBodies.isNotEmpty()) {
            val paras = txBodies.flatMap { parseDrawingTextParagraphs(it, ctx.theme) }
            if (paras.isNotEmpty()) {
                val spPr = el.descendant("spPr")
                var fill = spPr?.let { parseFill(it, ctx.theme) { resolveMedia(it) ?: "" } }
                var (lineHex, lineW, lineDash) = spPr?.let { parseLine(it, ctx.theme) }
                    ?: Triple(null, 0f, emptyList<Float>())
                if (fill == null || lineHex == null) {
                    val (styleFill, styleLine) = resolveStyleRefs(el, ctx.theme)
                    if (fill == null) fill = styleFill
                    if (lineHex == null) {
                        lineHex = styleLine.first; lineW = styleLine.second; lineDash = styleLine.third
                    }
                }
                val (geometry, pathSegs) = spPr?.let { parseGeometry(it) } ?: ("rect" to emptyList())
                return listOf(
                    DocSegment.ShapeBlock(
                        DocBlock.Shape(widthPt, heightPt, geometry, pathSegs, fill, lineHex, lineW, paras, lineDash, floatSide, hasShadow = hasShadowEffect(spPr))
                    )
                )
            }
        }
        // Picture (DrawingML blip or VML imagedata).
        val imageRel = el.descendants("blip").firstOrNull()?.attr("r:embed")
            ?: el.descendants("imagedata").firstOrNull()?.attr("r:id")
        if (imageRel != null) {
            resolveMedia(imageRel)?.let { path ->
                val img = DocBlock.Image(
                    path, widthPt, heightPt,
                    cropL = crop?.get(0) ?: 0f, cropT = crop?.get(1) ?: 0f,
                    cropR = crop?.get(2) ?: 0f, cropB = crop?.get(3) ?: 0f,
                    floatSide = floatSide
                )
                return listOf(DocSegment.Image(img))
            }
        }
        // Fallback: any text inside the drawing.
        val fallbackText = (el.descendants("t") + el.descendants("txbxContent"))
            .joinToString("") { it.textContent.orEmpty() }
            .trim()
        if (fallbackText.isNotBlank()) {
            return listOf(
                DocSegment.Text(DocParagraph(runs = listOf(StyleRun(fallbackText))))
            )
        }
        return emptyList()
    }

    /** Linearised Office Math: fractions become (num/den), everything else in order. */
    private fun collectMathText(el: Element): String {
        val sb = StringBuilder()
        fun rec(e: Element) {
            when (e.localName) {
                "f" -> {
                    sb.append("(")
                    e.kid("num")?.let(::rec)
                    sb.append("/")
                    e.kid("den")?.let(::rec)
                    sb.append(")")
                }
                "t" -> sb.append(e.textContent.orEmpty())
                else -> e.kidsAll().forEach(::rec)
            }
        }
        rec(el)
        return sb.toString()
    }

    private fun parseDocxParagraph(
        p: Element,
        ctx: DocxCtx,
        rels: Map<String, String>,
        baseDir: String
    ): DocxParaResult {
        val pPr = p.kid("pPr")
        val styleId = pPr?.kid("pStyle")?.attr("w:val") ?: ""
        val styleName = ctx.styleNames[styleId].orEmpty()
        val styleDef = resolveParaDefaults(styleId, ctx)
        val outline = pPr?.kid("outlineLvl")?.attr("w:val")?.toIntOrNull()
        val heading = when {
            outline != null -> (outline + 1).coerceIn(1, 3)
            styleDef.headingLevel != 0 -> styleDef.headingLevel
            else -> headingLevelForStyleName(styleName)
        }
        val align = pPr?.kid("jc")?.attr("w:val")?.let { v ->
            when (v) {
                "center" -> 1
                "right", "end" -> 2
                "both", "distribute" -> 3
                else -> 0
            }
        } ?: styleDef.align ?: 0
        val spacing = pPr?.kid("spacing")
        val spaceBefore = spacing?.attr("w:before")?.toFloatOrNull()?.div(20f) ?: styleDef.spaceBeforePt ?: 0f
        val spaceAfter = spacing?.attr("w:after")?.toFloatOrNull()?.div(20f) ?: styleDef.spaceAfterPt ?: 0f
        val lineRule = spacing?.attr("w:lineRule")
        val lineSpacing = spacing?.attr("w:line")?.toFloatOrNull()?.let {
            if (lineRule == "atLeast" || lineRule == "exact") it / 20f / 12f else it / 240f
        } ?: styleDef.lineSpacing ?: 0f
        val leftIndent = pPr?.kid("ind")?.attr("w:left")?.toFloatOrNull()?.div(20f)
            ?: styleDef.leftIndentPt ?: 0f

        var bullet = false
        var numbered = false
        var numFormat: String? = null
        var numSuffix = "."
        var listLevel = 0
        val numPr = pPr?.kid("numPr")
        val numId = numPr?.kid("numId")?.attr("w:val") ?: styleDef.numId
        val ilvl = numPr?.kid("ilvl")?.attr("w:val") ?: styleDef.ilvl ?: "0"
        listLevel = ilvl.toIntOrNull() ?: 0
        if (numId != null) {
            val info = ctx.numbering[numId to ilvl]
            if (info?.first == "bullet") {
                bullet = true
            } else if (info != null) {
                numbered = true
                numFormat = when (info.first) {
                    "lowerLetter" -> "lowerLetter"
                    "upperLetter" -> "upperLetter"
                    "lowerRoman" -> "lowerRoman"
                    "upperRoman" -> "upperRoman"
                    else -> "decimal"
                }
                numSuffix = info.second
            }
        }
        if (styleId.contains("ListBullet", true) || styleName.contains("list bullet", true)) bullet = true
        if (styleId.contains("ListNumber", true) || styleName.contains("list number", true) || styleName.contains("list paragraph", true)) {
            if (!bullet) numbered = true
        }

        val segments = ArrayList<DocSegment>()
        var runs = ArrayList<StyleRun>()
        val pendingNotes = ArrayList<String>()
        val paraCommentIds = LinkedHashSet<String>()
        val paraBookmarks = LinkedHashSet<String>()
        fun flush() {
            if (runs.isNotEmpty()) {
                segments.add(
                    DocSegment.Text(
                        DocParagraph(
                            runs = runs.toList(),
                            headingLevel = heading,
                            align = align,
                            spaceBeforePt = spaceBefore,
                            spaceAfterPt = spaceAfter,
                            lineSpacing = lineSpacing,
                            bullet = bullet,
                            numbered = numbered,
                            level = listLevel,
                            leftIndentPt = leftIndent,
                            footnotes = pendingNotes.toList(),
                            commentIds = paraCommentIds.toList(),
                            bookmarks = paraBookmarks.toList(),
                            numFormat = numFormat,
                            numSuffix = numSuffix
                        )
                    )
                )
                runs = ArrayList()
                pendingNotes.clear()
                // Keep ids whose comment range continues into the next segment.
                paraCommentIds.removeAll { it !in ctx.activeCommentRanges }
                paraBookmarks.clear()
            }
        }
        fun walkInline(container: Element) {
            for (child in container.kidsAll()) {
                when (child.localName) {
                    "r" -> {
                        val drawing = child.kidsAll()
                            .firstOrNull { it.localName == "drawing" || it.localName == "pict" }
                        if (drawing != null) {
                            flush()
                            segments.addAll(parseDocxDrawing(drawing, ctx, rels, baseDir))
                            continue
                        }
                        parseDocxRun(child, styleDef, ctx)?.let { parsed ->
                            when (parsed) {
                                is DocxRunParsed.Text -> runs.add(parsed.run)
                                DocxRunParsed.PageBreak -> {
                                    flush()
                                    segments.add(DocSegment.PageBreak)
                                }
                                DocxRunParsed.LineBreak -> runs.add(StyleRun("\n"))
                                is DocxRunParsed.Footnote -> {
                                    ctx.footnotes[parsed.key]?.let(pendingNotes::add)
                                }
                            }
                        }
                    }
                    "hyperlink" -> {
                        // External (r:id -> URL) and internal (w:anchor -> "#bookmark") links:
                        // tag the runs this hyperlink wraps so the writer can link/style them.
                        val anchor = child.attr("w:anchor")?.takeIf { it.isNotBlank() }
                        val target = anchor?.let { "#$it" }
                            ?: child.attr("r:id")?.let { rels[it] }
                        if (target == null) {
                            walkInline(child)
                        } else {
                            val before = runs.size
                            walkInline(child)
                            for (i in before until runs.size) {
                                val r = runs[i]
                                runs[i] = r.copy(
                                    linkUrl = target,
                                    underline = true,
                                    colorHex = r.colorHex
                                        ?: (ctx.theme.colors["hlink"] ?: "0563C1")
                                )
                            }
                        }
                    }
                    "smartTag", "sdt", "sdtContent", "ins" -> walkInline(child)
                    "AlternateContent" -> {
                        // Exactly one branch may render. Prefer the Choice (DrawingML shapes,
                        // equations) when it holds content we understand; the Fallback is the
                        // same content in legacy VML/picture form.
                        val choice = child.kid("Choice")
                        val fallback = child.kid("Fallback")
                        val choiceUsable = choice != null && (
                            choice.descendants("drawing").isNotEmpty() ||
                                choice.descendants("pict").isNotEmpty() ||
                                choice.descendants("oMath").isNotEmpty())
                        when {
                            choiceUsable && choice != null -> walkInline(choice)
                            fallback != null -> walkInline(fallback)
                            choice != null -> walkInline(choice)
                        }
                    }
                    "drawing", "pict" -> {
                        flush()
                        segments.addAll(parseDocxDrawing(child, ctx, rels, baseDir))
                    }
                    "oMath", "oMathPara" -> {
                        val text = collectMathText(child)
                        if (text.isNotBlank()) runs.add(StyleRun(text, italic = true))
                    }
                    "tbl" -> {
                        flush()
                        parseDocxTable(child, ctx, rels, baseDir)?.let { segments.add(DocSegment.TableBlock(it)) }
                    }
                    "ruby" -> {
                        // Phonetic guide: rubyBase is the content; the rt gloss follows it
                        // small and grey. (Previously ruby was skipped entirely.)
                        child.kid("rubyBase")?.let { walkInline(it) }
                        val gloss = child.kid("rt")?.descendants("t")
                            ?.joinToString("") { it.textContent.orEmpty() }.orEmpty()
                        if (gloss.isNotBlank()) {
                            runs.add(StyleRun(gloss, italic = true, sizePt = 7f, colorHex = "595959"))
                        }
                    }
                    "commentRangeStart" -> {
                        child.attr("w:id")?.let { id ->
                            ctx.activeCommentRanges.add(id)
                            paraCommentIds.add(id)
                        }
                    }
                    "commentRangeEnd" -> {
                        child.attr("w:id")?.let { id ->
                            paraCommentIds.add(id)
                            ctx.activeCommentRanges.remove(id)
                        }
                    }
                    "bookmarkStart" -> {
                        child.attr("w:name")?.takeIf { it.isNotBlank() }
                            ?.let { paraBookmarks.add(it) }
                    }
                    "bookmarkEnd", "proofErr", "permStart", "permEnd", "del" -> Unit
                }
            }
        }
        walkInline(p)
        flush()
        return DocxParaResult(segments)
    }

    private sealed interface DocxRunParsed {
        data class Text(val run: StyleRun) : DocxRunParsed
        data object PageBreak : DocxRunParsed
        data object LineBreak : DocxRunParsed
        data class Footnote(val key: String) : DocxRunParsed
    }

    private fun parseDocxRun(r: Element, styleDef: DocxParaDefaults, ctx: DocxCtx): DocxRunParsed? {
        val rPr = r.kid("rPr")
        val charStyleId = rPr?.kid("rStyle")?.attr("w:val")
        val base = mergeRun(
            mergeRun(styleDef.run, charStyleId?.let { resolveRunDefaults(it, ctx) } ?: DocxRunDefaults()),
            extractRunDefaults(rPr, ctx.theme)
        )

        val sb = StringBuilder()
        var pageBreak = false
        var lineBreak = false
        var footnoteKey: String? = null
        for (child in r.kidsAll()) {
            when (child.localName) {
                "t" -> sb.append(child.textContent.orEmpty())
                "tab" -> sb.append("\t")
                "cr" -> lineBreak = true
                "br" -> {
                    if (child.attr("w:type") == "page") pageBreak = true else lineBreak = true
                }
                "footnoteReference" -> footnoteKey = "n:" + (child.attr("w:id") ?: "")
                "endnoteReference" -> footnoteKey = "e:" + (child.attr("w:id") ?: "")
                "instrText" -> {
                    when (child.textContent?.trim()?.uppercase()) {
                        "PAGE" -> sb.append("{PAGE}")
                        "NUMPAGES" -> sb.append("{NUMPAGES}")
                    }
                }
            }
        }
        if (footnoteKey != null) return DocxRunParsed.Footnote(footnoteKey)
        if (pageBreak) return DocxRunParsed.PageBreak
        val text = sb.toString()
        if (text.isEmpty()) return if (lineBreak) DocxRunParsed.LineBreak else null
        val run = StyleRun(
            text = if (lineBreak) "$text\n" else text,
            bold = base.bold ?: false,
            italic = base.italic ?: false,
            sizePt = base.sizePt ?: 0f,
            colorHex = base.colorHex,
            underline = base.underline ?: false,
            strike = base.strike ?: false,
            fontFamily = base.fontFamily,
            charSpacingPt = rPr?.kid("spacing")?.attr("w:val")?.toFloatOrNull()?.div(20f) ?: 0f
        )
        return DocxRunParsed.Text(run)
    }

    private fun segmentsToCell(
        segments: List<DocSegment>,
        paragraphs: MutableList<DocParagraph>,
        images: MutableList<DocBlock.Image>
    ) {
        for (segment in segments) {
            when (segment) {
                is DocSegment.Text -> paragraphs.add(segment.paragraph)
                is DocSegment.Image -> images.add(segment.image)
                is DocSegment.ShapeBlock -> paragraphs.addAll(segment.shape.paragraphs)
                is DocSegment.ChartBlock -> {
                    val chart = segment.chart.chart
                    val text = chart.title ?: chart.series.joinToString("; ") {
                        it.name + ": " + it.values.joinToString(", ")
                    }
                    if (text.isNotBlank()) {
                        paragraphs.add(DocParagraph(runs = listOf(StyleRun(text, bold = true))))
                    }
                }
                is DocSegment.DiagramBlock -> segment.diagram.items.forEach { item ->
                    paragraphs.add(DocParagraph(runs = listOf(StyleRun(item))))
                }
                is DocSegment.Placeholder -> paragraphs.add(
                    DocParagraph(runs = listOf(StyleRun(segment.placeholder.label, italic = true)))
                )
                is DocSegment.TableBlock -> {
                    for (row in segment.table.rows) {
                        for (cell in row) {
                            val text = cell.plainText.trim()
                            if (text.isNotBlank()) {
                                paragraphs.add(DocParagraph(runs = listOf(StyleRun(text))))
                            }
                            images.addAll(cell.images)
                        }
                    }
                }
                DocSegment.PageBreak -> paragraphs.add(DocParagraph(runs = listOf(StyleRun("\n"))))
            }
        }
    }

    private fun parseDocxTable(
        tbl: Element,
        ctx: DocxCtx,
        rels: Map<String, String>,
        baseDir: String
    ): DocBlock.Table? {
        val weights = tbl.kid("tblGrid")?.kids("gridCol")
            ?.mapNotNull { it.attr("w:w")?.toFloatOrNull() } ?: emptyList()

        fun borderOf(container: Element?): Pair<String?, Float> {
            if (container == null) return null to 0f
            for (side in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
                val b = container.kid(side) ?: continue
                val v = b.attr("w:val")
                if (v == "nil" || v == "none") continue
                val color = b.attr("w:color")?.takeIf { it.length == 6 && hexToRgb(it) != null }
                val w = b.attr("w:sz")?.toFloatOrNull()?.div(8f) ?: 0.5f
                if (color != null || w > 0f) return color to w
            }
            return null to 0f
        }
        val (tblBorderHex, tblBorderW) = borderOf(tbl.kid("tblPr")?.kid("tblBorders"))
        val rows = ArrayList<List<DocTableCell>>()
        for (tr in tbl.kids("tr")) {
            val cells = ArrayList<DocTableCell>()
            for (tc in tr.kids("tc")) {
                val tcPr = tc.kid("tcPr")
                val fill = tcPr?.kid("shd")?.attr("w:fill")
                    ?.takeIf { it.length == 6 && hexToRgb(it) != null }
                val gridSpan = tcPr?.kid("gridSpan")?.attr("w:val")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                val vMergeEl = tcPr?.kid("vMerge")
                val covered = vMergeEl != null && vMergeEl.attr("w:val") != "restart"
                val paragraphs = ArrayList<DocParagraph>()
                val images = ArrayList<DocBlock.Image>()
                for (child in tc.kidsAll()) {
                    when (child.localName) {
                        "p" -> {
                            val result = parseDocxParagraph(child, ctx, rels, baseDir)
                            segmentsToCell(result.segments, paragraphs, images)
                        }
                        "tbl" -> {
                            parseDocxTable(child, ctx, rels, baseDir)?.let { nested ->
                                segmentsToCell(
                                    listOf(DocSegment.TableBlock(nested)), paragraphs, images
                                )
                            }
                        }
                    }
                }
                val (cellBorderHex, cellBorderW) = borderOf(tcPr?.kid("tcBorders"))
                cells.add(
                    DocTableCell(
                        paragraphs, images, fill, gridSpan, covered,
                        borderHex = cellBorderHex ?: tblBorderHex,
                        borderWidthPt = if (cellBorderHex != null) cellBorderW else tblBorderW
                    )
                )
            }
            if (cells.isNotEmpty()) rows.add(cells)
        }
        if (rows.isEmpty()) return null
        return DocBlock.Table(rows, weights)
    }

    // ------------------------------------------------------------------ PPTX

    private data class ParaDefaults(
        val sizePt: Float? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val colorHex: String? = null,
        val align: Int? = null,
        val bullet: Boolean? = null,
        val numbered: Boolean? = null,
        val spaceBeforePt: Float? = null,
        val spaceAfterPt: Float? = null,
        val lineSpacing: Float? = null
    )

    private fun mergeParaDefaults(base: ParaDefaults, overlay: ParaDefaults): ParaDefaults =
        ParaDefaults(
            sizePt = overlay.sizePt ?: base.sizePt,
            bold = overlay.bold ?: base.bold,
            italic = overlay.italic ?: base.italic,
            colorHex = overlay.colorHex ?: base.colorHex,
            align = overlay.align ?: base.align,
            bullet = overlay.bullet ?: base.bullet,
            numbered = overlay.numbered ?: base.numbered,
            spaceBeforePt = overlay.spaceBeforePt ?: base.spaceBeforePt,
            spaceAfterPt = overlay.spaceAfterPt ?: base.spaceAfterPt,
            lineSpacing = overlay.lineSpacing ?: base.lineSpacing
        )

    private fun mergeDefaultsMaps(
        maps: List<Map<Int, ParaDefaults>>
    ): Map<Int, ParaDefaults> {
        val levels = HashSet<Int>()
        maps.forEach { levels.addAll(it.keys) }
        return levels.associateWith { level ->
            maps.fold(ParaDefaults()) { acc, m -> m[level]?.let { mergeParaDefaults(acc, it) } ?: acc }
        }
    }

    private fun parseParaDefaultsEl(pPr: Element?, theme: OfficeTheme?): ParaDefaults {
        if (pPr == null) return ParaDefaults()
        val defRPr = pPr.kid("defRPr")
        val align = when (pPr.attr("algn")) {
            "ctr" -> 1
            "r" -> 2
            "just" -> 3
            "l" -> 0
            else -> null
        }
        val bullet: Boolean?
        val numbered: Boolean?
        when {
            pPr.kid("buNone") != null -> { bullet = false; numbered = false }
            pPr.kid("buChar") != null -> { bullet = true; numbered = false }
            pPr.kid("buAutoNum") != null -> { bullet = false; numbered = true }
            else -> { bullet = null; numbered = null }
        }
        return ParaDefaults(
            sizePt = defRPr?.attr("sz")?.toFloatOrNull()?.div(100f),
            bold = defRPr?.let { when (it.attr("b")) { "1" -> true; "0" -> false; else -> null } },
            italic = defRPr?.let { when (it.attr("i")) { "1" -> true; "0" -> false; else -> null } },
            colorHex = defRPr?.kid("solidFill")?.let { solidFillColor(it, theme) },
            align = align,
            bullet = bullet,
            numbered = numbered,
            spaceBeforePt = pPr.kid("spcBef")?.kid("spcPt")?.attr("val")?.toFloatOrNull()?.div(100f),
            spaceAfterPt = pPr.kid("spcAft")?.kid("spcPt")?.attr("val")?.toFloatOrNull()?.div(100f),
            lineSpacing = pPr.kid("lnSpc")?.kid("spcPct")?.attr("val")?.toFloatOrNull()?.div(100000f)
        )
    }

    private fun parseLstStyleElement(lstStyle: Element?, theme: OfficeTheme?): Map<Int, ParaDefaults> {
        if (lstStyle == null) return emptyMap()
        val out = HashMap<Int, ParaDefaults>()
        for (level in 1..9) {
            lstStyle.kid("lvl${level}pPr")?.let { out[level - 1] = parseParaDefaultsEl(it, theme) }
        }
        return out
    }

    fun parsePptx(entries: Map<String, ByteArray>): PptxModel {
        val presBytes = entries["ppt/presentation.xml"] ?: error("ppt/presentation.xml missing")
        val pres = parseXml(presBytes)
        val presRels = parseRels(entries["ppt/_rels/presentation.xml.rels"])
        val themePath = entries.keys
            .filter { it.startsWith("ppt/theme/") && it.endsWith(".xml") }
            .sorted().firstOrNull()
        val theme = parseTheme(themePath?.let { entries[it] })
        val ctx = PptxCtx(entries, theme)

        var pageW = 720f
        var pageH = 405f
        pres.documentElement.descendants("sldSz").firstOrNull()?.let { sz ->
            sz.attr("cx")?.toDoubleOrNull()?.let { pageW = (it / 12700.0).toFloat() }
            sz.attr("cy")?.toDoubleOrNull()?.let { pageH = (it / 12700.0).toFloat() }
        }

        val slidePaths = ArrayList<String>()
        val sldIdLst = pres.documentElement.descendants("sldIdLst").firstOrNull()
        sldIdLst?.kids("sld")?.forEach { sld ->
            val rid = sld.attr("r:id") ?: return@forEach
            val target = presRels[rid] ?: return@forEach
            slidePaths.add(resolvePath("ppt", target))
        }
        if (slidePaths.isEmpty()) {
            entries.keys
                .filter { Regex("ppt/slides/slide\\d+\\.xml").matches(it) }
                .sortedBy { slideNumberOf(it) }
                .forEach(slidePaths::add)
        }

        val slides = slidePaths.mapIndexed { index, path ->
            parsePptxSlide(path, index + 1, ctx)
        }
        // Resolve "#slide:<part>" jump targets to slide indices (slidePaths is in
        // presentation order); jumps to missing slides lose their link.
        val slideIndexByPath = slidePaths.withIndex().associate { (i, p) -> p to i }
        fun resolveSlideUrl(url: String?): String? {
            if (url == null || !url.startsWith("#slide:")) return url
            val part = resolvePath("ppt", url.removePrefix("#slide:"))
            val idx = slideIndexByPath[part] ?: return null
            return "#slide:$idx"
        }
        fun rewriteParaLinks(para: DocParagraph): DocParagraph {
            if (para.runs.none { it.linkUrl?.startsWith("#slide:") == true }) return para
            return para.copy(runs = para.runs.map { r ->
                if (r.linkUrl?.startsWith("#slide:") == true) {
                    r.copy(linkUrl = resolveSlideUrl(r.linkUrl))
                } else r
            })
        }
        val resolvedSlides = slides.map { slide ->
            slide.copy(
                links = slide.links.mapNotNull { l ->
                    resolveSlideUrl(l.url)?.let { l.copy(url = it) }
                },
                items = slide.items.map { item ->
                    when (item) {
                        is PptxItem.Text -> item.copy(
                            paragraphs = item.paragraphs.map(::rewriteParaLinks)
                        )
                        is PptxItem.Table -> item.copy(rows = item.rows.map { row ->
                            row.map { cell ->
                                cell.copy(paragraphs = cell.paragraphs.map(::rewriteParaLinks))
                            }
                        })
                        else -> item
                    }
                }
            )
        }
        val media = entries.filterKeys { it.startsWith("ppt/media/") }
        val sections = pres.documentElement.descendants("section")
            .mapNotNull { it.attr("name")?.takeIf { name -> name.isNotBlank() } }
        return PptxModel(pageW, pageH, resolvedSlides, media, sections)
    }

    private fun slideNumberOf(path: String): Int =
        Regex("slide(\\d+)\\.xml").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun emuToPt(emu: Double): Float = (emu / 12700.0).toFloat()

    private data class RectPt(
        val x: Float, val y: Float, val w: Float, val h: Float,
        val rotDeg: Float = 0f,
        val flipH: Boolean = false,
        val flipV: Boolean = false
    )

    private fun xfrmRect(shape: Element): RectPt? {
        val xfrm = shape.descendants("xfrm").firstOrNull() ?: return null
        val off = xfrm.kid("off") ?: return null
        val ext = xfrm.kid("ext") ?: return null
        val x = off.attr("x")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        val y = off.attr("y")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        val w = ext.attr("cx")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        val h = ext.attr("cy")?.toDoubleOrNull()?.let(::emuToPt) ?: return null
        return RectPt(
            x, y, w, h,
            rotDeg = xfrm.attr("rot")?.toFloatOrNull()?.div(60000f) ?: 0f,
            flipH = xfrm.attr("flipH") == "1",
            flipV = xfrm.attr("flipV") == "1"
        )
    }

    private data class GroupTransform(
        val offX: Float = 0f,
        val offY: Float = 0f,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f
    ) {
        fun map(r: RectPt): RectPt = RectPt(
            offX + r.x * scaleX,
            offY + r.y * scaleY,
            r.w * scaleX,
            r.h * scaleY,
            r.rotDeg, r.flipH, r.flipV
        )

        fun compose(child: GroupTransform): GroupTransform = GroupTransform(
            offX + child.offX * scaleX,
            offY + child.offY * scaleY,
            scaleX * child.scaleX,
            scaleY * child.scaleY
        )
    }

    private fun groupTransformOf(grpSp: Element): GroupTransform {
        val xfrm = grpSp.descendants("xfrm").firstOrNull() ?: return GroupTransform()
        val off = xfrm.kid("off")
        val ext = xfrm.kid("ext")
        val chOff = xfrm.kid("chOff")
        val chExt = xfrm.kid("chExt")
        val offX = off?.attr("x")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val offY = off?.attr("y")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val extW = ext?.attr("cx")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val extH = ext?.attr("cy")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val chX = chOff?.attr("x")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val chY = chOff?.attr("y")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val chW = chExt?.attr("cx")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val chH = chExt?.attr("cy")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val scaleX = if (chW > 0f && extW > 0f) extW / chW else 1f
        val scaleY = if (chH > 0f && extH > 0f) extH / chH else 1f
        return GroupTransform(offX - chX * scaleX, offY - chY * scaleY, scaleX, scaleY)
    }

    private data class PlaceholderInfo(
        val rect: RectPt?,
        val defaults: Map<Int, ParaDefaults> = emptyMap()
    )

    private data class MasterInfo(
        val items: List<PptxItem> = emptyList(),
        val background: PptxFill? = null,
        val defaultsByType: Map<String, Map<Int, ParaDefaults>> = emptyMap()
    )

    private data class LayoutInfo(
        val items: List<PptxItem> = emptyList(),
        val placeholders: Map<String, PlaceholderInfo> = emptyMap(),
        val background: PptxFill? = null,
        val master: MasterInfo? = null
    )

    private class PptxCtx(
        val entries: Map<String, ByteArray>,
        val theme: OfficeTheme,
        val layoutCache: MutableMap<String, LayoutInfo> = HashMap(),
        val masterCache: MutableMap<String, MasterInfo> = HashMap(),
        /** commentAuthors.xml parsed once for the whole deck (was re-parsed per slide). */
        var commentAuthors: Map<String, String>? = null
    )

    private val FOOTER_PH_TYPES = setOf("dt", "ftr", "slidNum")

    private fun phKey(ph: Element): String {
        val type = ph.attr("type") ?: "body"
        val idx = ph.attr("idx") ?: ""
        return "$type|$idx"
    }

    private fun parseSlideBackground(
        root: Element,
        rels: Map<String, String>,
        baseDir: String,
        theme: OfficeTheme
    ): PptxFill? {
        val bgPr = root.descendant("bg")?.kid("bgPr") ?: return null
        return parseFill(bgPr, theme) { rid -> rels[rid]?.let { resolvePath(baseDir, it) } }
    }

    private fun parsePlaceholders(root: Element, theme: OfficeTheme): Map<String, PlaceholderInfo> {
        val out = HashMap<String, PlaceholderInfo>()
        for (sp in root.descendants("sp")) {
            val ph = sp.descendant("ph") ?: continue
            val defaults = parseLstStyleElement(sp.kid("txBody")?.kid("lstStyle"), theme)
            out[phKey(ph)] = PlaceholderInfo(xfrmRect(sp), defaults)
        }
        return out
    }

    private fun relsForPart(path: String, entries: Map<String, ByteArray>): Map<String, String> {
        val file = path.substringAfterLast('/')
        val dir = path.substringBeforeLast('/')
        return parseRels(entries["$dir/_rels/$file.rels"])
    }

    private fun parseMaster(path: String, ctx: PptxCtx, slideNumber: Int): MasterInfo {
        ctx.masterCache[path]?.let { return it }
        val bytes = ctx.entries[path] ?: return MasterInfo()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return MasterInfo()
        val dir = path.substringBeforeLast('/')
        val rels = relsForPart(path, ctx.entries)
        val items = ArrayList<PptxItem>()
        root.descendants("spTree").firstOrNull()?.let { spTree ->
            appendPptxShapes(
                spTree, rels, ctx, 0, emptyMap(), emptyMap(), items,
                dir, GroupTransform(), decorative = true
            )
        }
        val txStyles = root.descendant("txStyles")
        fun fromStyle(name: String): Map<Int, ParaDefaults> =
            parseLstStyleElement(txStyles?.kid(name), ctx.theme)
        val titleDefaults = fromStyle("titleStyle")
        val bodyDefaults = fromStyle("bodyStyle")
        val otherDefaults = fromStyle("otherStyle")
        val defaultsByType = mapOf(
            "title" to titleDefaults, "ctrTitle" to titleDefaults,
            "body" to bodyDefaults, "subtitle" to bodyDefaults, "object" to bodyDefaults,
            "other" to otherDefaults
        )
        val info = MasterInfo(
            items = items,
            background = parseSlideBackground(root, rels, dir, ctx.theme),
            defaultsByType = defaultsByType
        )
        ctx.masterCache[path] = info
        return info
    }

    private fun parseLayout(path: String, ctx: PptxCtx, slideNumber: Int): LayoutInfo {
        ctx.layoutCache[path]?.let { return it }
        val bytes = ctx.entries[path] ?: return LayoutInfo()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return LayoutInfo()
        val dir = path.substringBeforeLast('/')
        val rels = relsForPart(path, ctx.entries)
        val items = ArrayList<PptxItem>()
        root.descendants("spTree").firstOrNull()?.let { spTree ->
            appendPptxShapes(
                spTree, rels, ctx, 0, emptyMap(), emptyMap(), items,
                dir, GroupTransform(), decorative = true, layoutLayer = true
            )
        }
        var info = LayoutInfo(
            items = items,
            placeholders = parsePlaceholders(root, ctx.theme),
            background = parseSlideBackground(root, rels, dir, ctx.theme)
        )
        ctx.layoutCache[path] = info
        val masterRel = rels.values.firstOrNull { it.contains("slideMaster") }
        if (masterRel != null) {
            val master = parseMaster(resolvePath(dir, masterRel), ctx, slideNumber)
            info = info.copy(master = master)
            ctx.layoutCache[path] = info
        }
        return info
    }

    private fun parsePptxSlide(
        slidePath: String,
        slideNumber: Int,
        ctx: PptxCtx
    ): PptxSlide {
        val bytes = ctx.entries[slidePath]
            ?: return PptxSlide(null, emptyList())
        val root = parseXml(bytes).documentElement
        val dir = slidePath.substringBeforeLast('/')
        val rels = relsForPart(slidePath, ctx.entries)

        val layoutRel = rels.values.firstOrNull { it.contains("slideLayout") }
        val layoutInfo = layoutRel?.let { parseLayout(resolvePath(dir, it), ctx, slideNumber) }
        val masterInfo = layoutInfo?.master

        val background = parseSlideBackground(root, rels, dir, ctx.theme)
            ?: layoutInfo?.background
            ?: masterInfo?.background

        val items = ArrayList<PptxItem>()
        masterInfo?.items?.let(items::addAll)
        layoutInfo?.items?.let(items::addAll)
        val links = ArrayList<PptxLink>()
        val spTree = root.descendants("spTree").firstOrNull()
        if (spTree != null) {
            appendPptxShapes(
                spTree, rels, ctx, slideNumber,
                layoutInfo?.placeholders ?: emptyMap(),
                masterInfo?.defaultsByType ?: emptyMap(),
                items, dir, GroupTransform(), decorative = false, links = links
            )
        }
        val title = items.filterIsInstance<PptxItem.Text>()
            .firstOrNull { item -> item.paragraphs.any { it.headingLevel == 9 } }
            ?.paragraphs?.firstOrNull { it.headingLevel == 9 }
            ?.plainText?.trim()?.takeIf { it.isNotBlank() }
        return PptxSlide(
            background = background,
            items = items,
            notes = parseNotesSlide(rels, dir, ctx, slideNumber),
            comments = parseSlideComments(rels, dir, ctx),
            links = links,
            hidden = root.attr("show") == "0",
            title = title
        )
    }

    /** Speaker notes: the body placeholder of the linked notesSlide part. */
    private fun parseNotesSlide(
        rels: Map<String, String>,
        dir: String,
        ctx: PptxCtx,
        slideNumber: Int
    ): List<DocParagraph> {
        val notesTarget = rels.values.firstOrNull { it.contains("notesSlide") } ?: return emptyList()
        val path = resolvePath(dir, notesTarget)
        val bytes = ctx.entries[path] ?: return emptyList()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyList()
        val notesRels = relsForPart(path, ctx.entries)
        for (sp in root.descendants("sp")) {
            val ph = sp.descendant("ph") ?: continue
            val type = ph.attr("type") ?: "body"
            if (type == "sldImg" || type == "sldNum") continue
            val txBody = sp.kid("txBody") ?: continue
            val paras = parsePptxParagraphs(txBody, slideNumber, 0, emptyMap(), ctx.theme, 1f, notesRels)
            if (paras.isNotEmpty()) return paras
        }
        return emptyList()
    }

    /** Reviewer comments (ppt/comments) linked from this slide, with authors when present. */
    private fun parseSlideComments(
        rels: Map<String, String>,
        dir: String,
        ctx: PptxCtx
    ): List<PptxComment> {
        val authors = ctx.commentAuthors
            ?: parseCommentAuthors(ctx.entries).also { ctx.commentAuthors = it }
        val out = ArrayList<PptxComment>()
        for (target in rels.values) {
            if (!target.contains("comment")) continue
            val bytes = ctx.entries[resolvePath(dir, target)] ?: continue
            val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: continue
            for (cm in root.descendants("cm")) {
                val text = cm.kid("text")?.textContent?.trim().orEmpty()
                if (text.isEmpty()) continue
                val pos = cm.kid("pos")
                val x = pos?.attr("x")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
                val y = pos?.attr("y")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
                out.add(PptxComment(text, x, y, authors[cm.attr("authorId")] ?: ""))
            }
        }
        return out
    }

    /** ppt/commentAuthors.xml: authorId on a comment is the 0-based index into authorLst. */
    private fun parseCommentAuthors(entries: Map<String, ByteArray>): Map<String, String> {
        val bytes = entries.entries.firstOrNull { it.key.contains("commentAuthors") }?.value
            ?: return emptyMap()
        val root = runCatching { parseXml(bytes).documentElement }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, String>()
        root.descendants("author").forEachIndexed { index, author ->
            author.attr("name")?.let { out[index.toString()] = it }
        }
        return out
    }

    private fun appendPptxShapes(
        container: Element,
        rels: Map<String, String>,
        ctx: PptxCtx,
        slideNumber: Int,
        placeholders: Map<String, PlaceholderInfo>,
        masterDefaults: Map<String, Map<Int, ParaDefaults>>,
        out: MutableList<PptxItem>,
        baseDir: String,
        transform: GroupTransform,
        decorative: Boolean,
        inheritedFill: PptxFill? = null,
        links: MutableList<PptxLink>? = null,
        layoutLayer: Boolean = false
    ) {
        fun resolveMedia(rid: String): String? =
            rels[rid]?.let { resolvePath(baseDir, it) }
        for (child in container.kidsAll()) {
            when (child.localName) {
                "sp" -> {
                    val ph = child.descendant("ph")
                    // Decorative (master/layout) placeholders don't render on slides, except
                    // the standard footer placeholders that layouts carry for every slide.
                    if (decorative && ph != null &&
                        !(layoutLayer && (ph.attr("type") ?: "body") in FOOTER_PH_TYPES)
                    ) continue
                    val spPr = child.kid("spPr")
                    val rawRect = xfrmRect(child)
                        ?: ph?.let { placeholders[phKey(it)]?.rect }
                        ?: continue
                    val rect = transform.map(rawRect)
                    var fill = spPr?.let { parseFill(it, ctx.theme) { resolveMedia(it) } }
                    var (lineHex, lineW, lineDash) = spPr?.let { parseLine(it, ctx.theme) }
                        ?: Triple(null, 0f, emptyList<Float>())
                    if (fill == null || lineHex == null) {
                        val (styleFill, styleLine) = resolveStyleRefs(child, ctx.theme)
                        if (fill == null) fill = styleFill
                        if (lineHex == null) {
                            lineHex = styleLine.first; lineW = styleLine.second; lineDash = styleLine.third
                        }
                    }
                    if (fill == null) fill = inheritedFill
                    val (geometry, pathSegs) = spPr?.let { parseGeometry(it) }
                        ?: ("rect" to emptyList())
                    val shapeShadow = hasShadowEffect(spPr)
                    val linkSink = links
                    if (linkSink != null && !decorative) {
                        val url = hlinkTarget(child.descendants("cNvPr").firstOrNull(), rels)
                        if (url != null) {
                            linkSink.add(PptxLink(rect.x, rect.y, rect.w, rect.h, url))
                        }
                    }
                    if (child.descendant("oleObj") != null) {
                        val pic = fill as? PptxFill.Picture
                        if (pic != null) {
                            out.add(
                                PptxItem.Image(
                                    rect.x, rect.y, rect.w, rect.h, pic.mediaPath,
                                    rect.rotDeg, rect.flipH, rect.flipV
                                )
                            )
                        } else {
                            out.add(
                                PptxItem.Placeholder(
                                    rect.x, rect.y, rect.w, rect.h, "Embedded object"
                                )
                            )
                        }
                        continue
                    }
                    val txBody = child.kid("txBody")
                    val phType = ph?.attr("type")
                    val defaults = mergeDefaultsMaps(
                        listOf(
                            masterDefaults[phType ?: "other"] ?: masterDefaults["other"] ?: emptyMap(),
                            ph?.let { placeholders[phKey(it)]?.defaults } ?: emptyMap(),
                            txBody?.kid("lstStyle")?.let { parseLstStyleElement(it, ctx.theme) } ?: emptyMap()
                        )
                    )
                    val headingLevel = if (phType == "title" || phType == "ctrTitle") 9 else 0
                    val fontScale = txBody?.kid("bodyPr")?.kid("normAutofit")
                        ?.attr("fontScale")?.toFloatOrNull()?.div(100000f) ?: 1f
                    val paragraphs = txBody?.let {
                        parsePptxParagraphs(it, slideNumber, headingLevel, defaults, ctx.theme, fontScale, rels)
                    } ?: emptyList()
                    val hasVisual = fill != null || lineHex != null ||
                        pathSegs.isNotEmpty() || geometry != "rect"
                    if (paragraphs.isEmpty() && !hasVisual) continue
                    val bodyPr = txBody?.kid("bodyPr")
                    val overflowText = bodyPr?.attr("wrap") == "none" || bodyPr?.kid("spAutoSize") != null
                    fun inset(name: String, defaultPt: Float): Float =
                        bodyPr?.attr(name)?.toDoubleOrNull()?.let(::emuToPt) ?: defaultPt
                    val anchor = when (bodyPr?.attr("anchor")) {
                        "ctr" -> 1
                        "b" -> 2
                        else -> 0
                    }
                    out.add(
                        PptxItem.Text(
                            xPt = rect.x, yPt = rect.y, wPt = rect.w, hPt = rect.h,
                            insetLeftPt = inset("lIns", 7.2f),
                            insetRightPt = inset("rIns", 7.2f),
                            insetTopPt = inset("tIns", 3.6f),
                            verticalAnchor = anchor,
                            paragraphs = paragraphs,
                            fill = fill,
                            lineHex = lineHex,
                            lineWidthPt = lineW,
                            geometry = geometry,
                            pathSegs = pathSegs,
                            adjs = presetAdjs(spPr),
                            rotationDeg = rect.rotDeg,
                            flipH = rect.flipH,
                            flipV = rect.flipV,
                            lineDash = lineDash,
                            overflowText = overflowText,
                            hasShadow = shapeShadow,
                            vertText = when (bodyPr?.attr("vert")) {
                                "vert", "eaVert", "wordArtVert" -> 1
                                "vert270" -> 2
                                else -> 0
                            }
                        )
                    )
                }
                "pic" -> {
                    val rawRect = xfrmRect(child) ?: continue
                    val rect = transform.map(rawRect)
                    val picLinkSink = links
                    if (picLinkSink != null && !decorative) {
                        val url = hlinkTarget(child.descendants("cNvPr").firstOrNull(), rels)
                        if (url != null) {
                            picLinkSink.add(PptxLink(rect.x, rect.y, rect.w, rect.h, url))
                        }
                    }
                    val embed = child.descendants("blip").firstOrNull()?.attr("r:embed")
                    if (embed != null) {
                        val target = rels[embed] ?: continue
                        val srcRect = child.kid("spPr")?.kid("blipFill")?.kid("srcRect")
                        fun cropPart(name: String): Float =
                            srcRect?.attr(name)?.toFloatOrNull()?.div(100000f)?.coerceIn(0f, 0.95f) ?: 0f
                        out.add(
                            PptxItem.Image(
                                rect.x, rect.y, rect.w, rect.h, resolvePath(baseDir, target),
                                rect.rotDeg, rect.flipH, rect.flipV,
                                cropL = cropPart("l"), cropT = cropPart("t"),
                                cropR = cropPart("r"), cropB = cropPart("b")
                            )
                        )
                    } else if (child.descendant("mediaFile") != null) {
                        out.add(PptxItem.Placeholder(rect.x, rect.y, rect.w, rect.h, "Video"))
                    }
                }
                "graphicFrame" -> {
                    val rawRect = xfrmRect(child) ?: continue
                    val rect = transform.map(rawRect)
                    val frameLinkSink = links
                    if (frameLinkSink != null && !decorative) {
                        val url = hlinkTarget(child.descendants("cNvPr").firstOrNull(), rels)
                        if (url != null) {
                            frameLinkSink.add(PptxLink(rect.x, rect.y, rect.w, rect.h, url))
                        }
                    }
                    val chartEl = child.descendant("chart")
                    if (chartEl != null) {
                        val rid = chartEl.attr("r:id")
                        val chartPath = rid?.let { resolveMedia(it) }
                        val chart = chartPath?.let { ctx.entries[it] }
                            ?.let { parseChartPart(it, ctx.theme) }
                        if (chart != null && chart.series.isNotEmpty()) {
                            out.add(PptxItem.Chart(rect.x, rect.y, rect.w, rect.h, chart))
                        } else {
                            out.add(PptxItem.Placeholder(rect.x, rect.y, rect.w, rect.h, "Chart"))
                        }
                        continue
                    }
                    val dmRid = child.descendant("relIds")?.attr("r:dm")
                    if (dmRid != null) {
                        val path = resolveMedia(dmRid)
                        val items = parseDiagramData(path?.let { ctx.entries[it] })
                        if (items.isNotEmpty()) {
                            out.add(PptxItem.Diagram(rect.x, rect.y, rect.w, rect.h, items))
                        } else {
                            out.add(PptxItem.Placeholder(rect.x, rect.y, rect.w, rect.h, "Diagram"))
                        }
                        continue
                    }
                    val tbl = child.descendant("tbl") ?: continue
                    val colWidths = tbl.kid("tblGrid")?.kids("gridCol")
                        ?.mapNotNull { it.attr("w")?.toDoubleOrNull()?.let(::emuToPt) } ?: emptyList()
                    val tblPr = tbl.kid("tblPr")
                    val firstRow = tblPr?.attr("firstRow") == "1"
                    val bandRow = tblPr?.attr("bandRow") == "1"
                    val accent1 = ctx.theme?.colors?.get("accent1") ?: "4472C4"
                    val rows = ArrayList<List<PptxTableCell>>()
                    val rowHeights = ArrayList<Float>()
                    for ((rowIndex, tr) in tbl.kids("tr").withIndex()) {
                        val rowH = tr.attr("h")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
                        val cells = ArrayList<PptxTableCell>()
                        for (tc in tr.kids("tc")) {
                            val tcPr = tc.kid("tcPr")
                            // Any explicit tcPr fill (incl. noFill) wins over table-style defaults.
                            var cellFill = tcPr?.let { parseFill(it, ctx.theme) { rid -> resolveMedia(rid) } }
                            if (cellFill == null) {
                                cellFill = when {
                                    firstRow && rowIndex == 0 ->
                                        PptxFill.Solid(applyColorMods(accent1, listOf("shade" to 0.72f)))
                                    bandRow && rowIndex % 2 == 1 ->
                                        PptxFill.Solid(applyColorMods(accent1, listOf("tint" to 0.82f)))
                                    else -> null
                                }
                            }
                            val tx = tc.kid("txBody")
                            var paragraphs = tx?.let {
                                parsePptxParagraphs(it, slideNumber, 0, emptyMap(), ctx.theme, 1f, rels)
                            } ?: emptyList()
                            if (firstRow && rowIndex == 0 && cellFill != null && cellFill !is PptxFill.None) {
                                // Default table-style headers are white bold unless a run says otherwise.
                                paragraphs = paragraphs.map { para ->
                                    para.copy(runs = para.runs.map { run ->
                                        if (run.colorHex == null) run.copy(colorHex = "FFFFFF", bold = true) else run
                                    })
                                }
                            }
                            val borders = TableBorders(
                                top = parseCellBorder(tcPr, "lnT", ctx.theme),
                                bottom = parseCellBorder(tcPr, "lnB", ctx.theme),
                                left = parseCellBorder(tcPr, "lnL", ctx.theme),
                                right = parseCellBorder(tcPr, "lnR", ctx.theme)
                            ).takeIf {
                                it.top != null || it.bottom != null ||
                                    it.left != null || it.right != null
                            }
                            cells.add(
                                PptxTableCell(
                                    paragraphs = paragraphs,
                                    fill = cellFill,
                                    gridSpan = tc.attr("gridSpan")?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                                    rowSpan = tc.attr("rowSpan")?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                                    covered = tc.attr("hMerge") == "1" || tc.attr("vMerge") == "1",
                                    vAnchor = when (tcPr?.attr("anchor")) {
                                        "ctr" -> 1
                                        "b" -> 2
                                        else -> 0
                                    },
                                    borders = borders,
                                    marginTopPt = tcPr?.attr("marT")?.toDoubleOrNull()?.let(::emuToPt) ?: 3.6f,
                                    marginBottomPt = tcPr?.attr("marB")?.toDoubleOrNull()?.let(::emuToPt) ?: 3.6f,
                                    marginLeftPt = tcPr?.attr("marL")?.toDoubleOrNull()?.let(::emuToPt) ?: 7.2f,
                                    marginRightPt = tcPr?.attr("marR")?.toDoubleOrNull()?.let(::emuToPt) ?: 7.2f
                                )
                            )
                        }
                        if (cells.isNotEmpty()) {
                            rows.add(cells)
                            rowHeights.add(rowH)
                        }
                    }
                    if (rows.isNotEmpty()) {
                        out.add(PptxItem.Table(rect.x, rect.y, rect.w, rows, colWidths, rowHeights))
                    }
                }
                "cxnSp" -> {
                    val rawRect = xfrmRect(child) ?: continue
                    val rect = transform.map(rawRect)
                    val spPr = child.kid("spPr")
                    var (lineHex, lineW, lineDash) = spPr?.let { parseLine(it, ctx.theme) }
                        ?: Triple(null, 0f, emptyList<Float>())
                    if (lineHex == null) {
                        val (_, styleLine) = resolveStyleRefs(child, ctx.theme)
                        if (styleLine.first != null) {
                            lineHex = styleLine.first; lineW = styleLine.second; lineDash = styleLine.third
                        }
                    }
                    if (lineHex == null) { lineHex = "404040"; lineW = 1f }
                    val txBody = child.kid("txBody")
                    val paragraphs = txBody?.let {
                        parsePptxParagraphs(it, slideNumber, 0, emptyMap(), ctx.theme, 1f, rels)
                    } ?: emptyList()
                    out.add(
                        PptxItem.Text(
                            xPt = rect.x, yPt = rect.y, wPt = rect.w, hPt = rect.h,
                            insetLeftPt = 0f, insetRightPt = 0f, insetTopPt = 0f,
                            verticalAnchor = 0,
                            paragraphs = paragraphs,
                            fill = null,
                            lineHex = lineHex,
                            lineWidthPt = lineW,
                            geometry = "line",
                            pathSegs = emptyList(),
                            rotationDeg = rect.rotDeg,
                            flipH = rect.flipH,
                            flipV = rect.flipV,
                            lineDash = lineDash,
                            hasShadow = hasShadowEffect(spPr)
                        )
                    )
                }
                "grpSp" -> {
                    val local = groupTransformOf(child)
                    val grpFill = child.kid("spPr")
                        ?.let { parseFill(it, ctx.theme) { resolveMedia(it) } } ?: inheritedFill
                    appendPptxShapes(
                        child, rels, ctx, slideNumber, placeholders, masterDefaults, out,
                        baseDir, transform.compose(local), decorative, grpFill, links, layoutLayer
                    )
                }
                "AlternateContent" -> {
                    // The Fallback carries PowerPoint's own rendered shapes/picture for this
                    // content (SmartArt, equations, SVG), so draw it first; the Choice is
                    // newer markup we may only half-understand. Fall through to the Choice
                    // when the Fallback produced nothing.
                    val before = out.size
                    child.kid("Fallback")?.let { fallback ->
                        appendPptxShapes(
                            fallback, rels, ctx, slideNumber, placeholders, masterDefaults, out,
                            baseDir, transform, decorative, inheritedFill, links, layoutLayer
                        )
                    }
                    if (out.size == before) {
                        child.kid("Choice")?.let { choice ->
                            appendPptxShapes(
                                choice, rels, ctx, slideNumber, placeholders, masterDefaults, out,
                                baseDir, transform, decorative, inheritedFill, links, layoutLayer
                            )
                        }
                    }
                }
                "contentPart" -> {
                    val rawRect = xfrmRect(child) ?: continue
                    val rect = transform.map(rawRect)
                    out.add(
                        PptxItem.Placeholder(rect.x, rect.y, rect.w, rect.h, "Embedded object")
                    )
                }
                else -> Unit // freeform/extLst-only nodes without geometry are skipped
            }
        }
    }

    private fun parsePptxParagraphs(
        txBody: Element,
        slideNumber: Int,
        headingLevel: Int,
        defaults: Map<Int, ParaDefaults>,
        theme: OfficeTheme,
        fontScale: Float,
        rels: Map<String, String> = emptyMap()
    ): List<DocParagraph> {
        val out = ArrayList<DocParagraph>()
        for (p in txBody.kids("p")) {
            out.add(parsePptxParagraph(p, slideNumber, headingLevel, defaults, theme, fontScale, rels))
        }
        return out.filter { it.runs.isNotEmpty() }
    }

    private fun parsePptxParagraph(
        p: Element,
        slideNumber: Int,
        headingLevel: Int,
        defaults: Map<Int, ParaDefaults>,
        theme: OfficeTheme,
        fontScale: Float,
        rels: Map<String, String> = emptyMap()
    ): DocParagraph {
        val pPr = p.kid("pPr")
        val level = pPr?.attr("lvl")?.toIntOrNull() ?: 0
        val def = defaults[level] ?: defaults[0] ?: ParaDefaults()
        val align = when (pPr?.attr("algn")) {
            "ctr" -> 1
            "r" -> 2
            "just" -> 3
            "l" -> 0
            else -> def.align ?: 0
        }
        val lineSpacing = pPr?.kid("lnSpc")?.kid("spcPct")?.attr("val")?.toFloatOrNull()
            ?.div(100000f) ?: def.lineSpacing ?: 0f
        val bullet = when {
            pPr?.kid("buNone") != null -> false
            pPr?.kid("buChar") != null -> true
            pPr?.kid("buAutoNum") != null -> false
            else -> def.bullet ?: false
        }
        val numbered = when {
            pPr?.kid("buNone") != null -> false
            pPr?.kid("buAutoNum") != null -> true
            pPr?.kid("buChar") != null -> false
            else -> def.numbered ?: false
        }
        val (numFormat, numSuffix) = when (pPr?.kid("buAutoNum")?.attr("type")) {
            "alphaLc" -> "lowerLetter" to "."
            "alphaUc" -> "upperLetter" to "."
            "romanLc" -> "lowerRoman" to "."
            "romanUc" -> "upperRoman" to "."
            "arabicParenR" -> "decimal" to ")"
            "alphaLcParenR" -> "lowerLetter" to ")"
            "alphaUcParenR" -> "upperLetter" to ")"
            "romanLcParenR" -> "lowerRoman" to ")"
            "romanUcParenR" -> "upperRoman" to ")"
            else -> "decimal" to "."
        }
        val spaceBefore = pPr?.kid("spcBef")?.kid("spcPt")?.attr("val")?.toFloatOrNull()
            ?.div(100f) ?: def.spaceBeforePt ?: 0f
        val spaceAfter = pPr?.kid("spcAft")?.kid("spcPt")?.attr("val")?.toFloatOrNull()
            ?.div(100f) ?: def.spaceAfterPt ?: 0f
        val leftIndent = pPr?.attr("marL")?.toDoubleOrNull()?.let(::emuToPt) ?: 0f
        val endSz = p.descendant("endParaRPr")?.attr("sz")?.toFloatOrNull()?.div(100f) ?: 0f

        val runs = ArrayList<StyleRun>()
        fun walkRuns(container: Element) {
            for (child in container.kidsAll()) {
                when (child.localName) {
                    "r" -> {
                        val rPr = child.kid("rPr")
                        val text = child.kid("t")?.textContent.orEmpty()
                        if (text.isEmpty()) continue
                        val linkUrl = hlinkTarget(rPr, rels)
                        val size = (rPr?.attr("sz")?.toFloatOrNull()?.div(100f)
                            ?: def.sizePt ?: endSz) * fontScale
                        val bold = when (rPr?.attr("b")) {
                            "1" -> true
                            "0" -> false
                            else -> def.bold ?: false
                        }
                        val italic = when (rPr?.attr("i")) {
                            "1" -> true
                            "0" -> false
                            else -> def.italic ?: false
                        }
                        val fill = rPr?.kid("solidFill")?.let { solidFillColor(it, theme) }
                            ?: def.colorHex
                            ?: linkUrl?.let { theme.colors["hlink"] }
                        runs.add(
                            StyleRun(
                                text = text,
                                bold = bold,
                                italic = italic,
                                sizePt = size,
                                colorHex = fill,
                                strike = rPr?.attr("strike") != null && rPr?.attr("strike") != "noStrike",
                                fontFamily = fontFamilyForType(rPr?.kid("latin")?.attr("typeface")),
                                charSpacingPt = rPr?.attr("spc")?.toFloatOrNull()?.div(100f) ?: 0f,
                                underline = linkUrl != null ||
                                    (rPr?.attr("u") != null && rPr?.attr("u") != "none"),
                                linkUrl = linkUrl,
                                shadow = hasShadowEffect(rPr)
                            )
                        )
                    }
                    "fld" -> {
                        val type = child.attr("type")
                        val placeholder = when (type) {
                            // Master/layout copies are parsed once with slideNumber 0; the
                            // writer substitutes {SLIDENUM} with each slide's real number.
                            "slidenum" -> if (slideNumber > 0) slideNumber.toString()
                                else child.kid("t")?.textContent?.takeIf { it.isNotBlank() } ?: "{SLIDENUM}"
                            "datetime" -> child.kid("t")?.textContent.orEmpty()
                            else -> child.kid("t")?.textContent.orEmpty()
                        }
                        if (placeholder.isNotEmpty()) runs.add(StyleRun(placeholder))
                    }
                    "br" -> runs.add(StyleRun("\n"))
                    // Equations stored as Office Math (a14:m / m:oMath) inside the paragraph.
                    "oMath", "m" -> {
                        val text = collectMathText(child)
                        if (text.isNotBlank()) runs.add(StyleRun(text, italic = true))
                    }
                    "AlternateContent" -> {
                        val choice = child.kid("Choice")
                        val target = if (choice != null && choice.descendants("oMath").isNotEmpty()) {
                            choice
                        } else {
                            child.kid("Fallback") ?: choice
                        }
                        target?.let(::walkRuns)
                    }
                }
            }
        }
        walkRuns(p)
        return DocParagraph(
            runs = runs,
            headingLevel = headingLevel,
            align = align,
            spaceBeforePt = spaceBefore,
            spaceAfterPt = spaceAfter,
            lineSpacing = lineSpacing,
            bullet = bullet,
            numbered = numbered,
            level = level,
            leftIndentPt = leftIndent,
            numFormat = if (numbered) numFormat else null,
            numSuffix = numSuffix
        )
    }
}
