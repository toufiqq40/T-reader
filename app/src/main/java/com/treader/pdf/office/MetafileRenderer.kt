package com.treader.pdf.office

import android.graphics.Bitmap
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Vector rendering for Windows metafiles (EMF and WMF), which Android/PDFBox
 * cannot rasterize. A subset interpreter plays the record stream back as PDF
 * drawing operators in the target box: mapping modes with window/viewport
 * transforms and world transforms, pens/brushes/fonts, paths (lines, beziers,
 * arcs, pies), text, rectangle clipping, and embedded DIB bitmaps (converted
 * to PNG images). Anything outside the subset (EMF+ comment groups, regions,
 * palettes, pattern brushes, hatch fills are approximated as solid) is skipped
 * record by record, so an unsupported feature degrades the picture instead of
 * failing the conversion.
 *
 * Drawing happens in a local frame: origin at the box's top-left in slide
 * points, x right, y down. [draw] maps that frame to PDF coordinates through
 * ([x0], [originYPdf]): pdfX = x0 + localX, pdfY = originYPdf - localY.
 */
internal object MetafileRenderer {

    enum class Kind { EMF, WMF }

    fun detect(bytes: ByteArray): Kind? {
        // EMF: first record is EMR_HEADER (type 1) with the " EMF" signature.
        if (bytes.size >= 44 && u32At(bytes, 0) == 1L &&
            bytes[40] == 0x20.toByte() && bytes[41] == 0x45.toByte() &&
            bytes[42] == 0x4D.toByte() && bytes[43] == 0x46.toByte()
        ) return Kind.EMF
        // Placeable WMF: key 0x9AC6CDD7.
        if (bytes.size >= 4 && bytes[0] == 0xCD.toByte() && bytes[1] == 0xD7.toByte() &&
            bytes[2] == 0xC6.toByte() && bytes[3] == 0x9A.toByte()
        ) return Kind.WMF
        // Standard WMF: type 1|2, header size 9 words, version 0x0300.
        if (bytes.size >= 18 && (u16At(bytes, 0) == 1 || u16At(bytes, 0) == 2) &&
            u16At(bytes, 2) == 9 && u16At(bytes, 4) == 0x0300
        ) return Kind.WMF
        return null
    }

    /** Logical bounds from the metafile header, or null when it carries none. */
    internal fun headerBounds(bytes: ByteArray, kind: Kind): FloatArray? = when (kind) {
        Kind.EMF ->
            if (bytes.size >= 24) floatArrayOf(
                i32At(bytes, 8).toFloat(), i32At(bytes, 12).toFloat(),
                i32At(bytes, 16).toFloat(), i32At(bytes, 20).toFloat()
            ) else null
        Kind.WMF ->
            if (bytes.size >= 22 && bytes[0] == 0xCD.toByte() && bytes[1] == 0xD7.toByte()) {
                floatArrayOf(
                    i16At(bytes, 14).toFloat(), i16At(bytes, 16).toFloat(),
                    i16At(bytes, 18).toFloat(), i16At(bytes, 20).toFloat()
                )
            } else null
    }

    /**
     * Draws [bytes] into the box of size ([w], [h]) in local slide points.
     * Returns false when [bytes] is not a supported metafile.
     */
    fun draw(
        cs: PDPageContentStream,
        document: PDDocument,
        bytes: ByteArray,
        x0: Float,
        originYPdf: Float,
        w: Float,
        h: Float
    ): Boolean {
        val kind = detect(bytes) ?: return false
        if (w <= 0f || h <= 0f) return true
        val player = Player(cs, document, bytes, x0, originYPdf, w, h)
        cs.saveGraphicsState()
        try {
            player.play(kind)
        } catch (_: Exception) {
            // Partial drawing is acceptable; the picture is already unusable
            // as a raster image, so never fail the whole conversion over it.
        }
        runCatching { player.releaseClipSaves() }
        runCatching { cs.restoreGraphicsState() }
        return true
    }

    // ------------------------------------------------------------ byte readers

    internal fun u16At(b: ByteArray, off: Int): Int =
        if (off + 2 <= b.size) (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) else 0

    internal fun i16At(b: ByteArray, off: Int): Int {
        val v = u16At(b, off)
        return if (v and 0x8000 != 0) v - 0x10000 else v
    }

    internal fun u32At(b: ByteArray, off: Int): Long =
        if (off + 4 <= b.size) {
            (b[off].toLong() and 0xFF) or ((b[off + 1].toLong() and 0xFF) shl 8) or
                ((b[off + 2].toLong() and 0xFF) shl 16) or ((b[off + 3].toLong() and 0xFF) shl 24)
        } else 0L

    internal fun i32At(b: ByteArray, off: Int): Int =
        if (off + 4 <= b.size) {
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or (b[off + 3].toInt() shl 24)
        } else 0

    // ------------------------------------------------------------ model

    private data class Pen(val widthLogical: Float, val style: Int, val color: Int)
    private data class Brush(val style: Int, val color: Int)
    private data class FontInfo(val height: Float, val weight: Int, val italic: Boolean, val face: String)

    /** Affine map from logical coords to local box coords (y down): x' = a*x + c*y + e, y' = b*x + d*y + f. */
    private data class Ctm(val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float) {
        /** The transform that applies this map first, then [next]. */
        fun then(next: Ctm): Ctm = Ctm(
            a = next.a * a + next.c * b,
            b = next.b * a + next.d * b,
            c = next.a * c + next.c * d,
            d = next.b * c + next.d * d,
            e = next.a * e + next.c * f + next.e,
            f = next.b * e + next.d * f + next.f
        )

        fun mapX(x: Float, y: Float) = a * x + c * y + e
        fun mapY(x: Float, y: Float) = b * x + d * y + f
        fun scaleX() = sqrt(a * a + b * b)
        fun scaleY() = sqrt(c * c + d * d)

        companion object {
            val IDENTITY = Ctm(1f, 0f, 0f, 1f, 0f, 0f)
        }
    }

    private class DcState {
        var mapMode = 1 // MM_TEXT
        var winOrgX = 0f
        var winOrgY = 0f
        var winExtX = 1f
        var winExtY = 1f
        var vpOrgX = 0f
        var vpOrgY = 0f
        var vpExtX = 1f
        var vpExtY = 1f
        var world: Ctm? = null
        var pen: Pen? = Pen(1f, 0, 0x000000)
        var brush: Brush? = Brush(0, 0xFFFFFF)
        var font: FontInfo? = null
        var textColor = 0x000000
        var bkColor = 0xFFFFFF
        var bkMode = 1 // TRANSPARENT
        var polyFill = 1 // ALTERNATE (even-odd)
        var textAlign = 0
        var arcDirection = 2 // AD_COUNTERCLOCKWISE
        var clipLevel = 0

        fun copy(): DcState {
            val s = DcState()
            s.mapMode = mapMode
            s.winOrgX = winOrgX; s.winOrgY = winOrgY
            s.winExtX = winExtX; s.winExtY = winExtY
            s.vpOrgX = vpOrgX; s.vpOrgY = vpOrgY
            s.vpExtX = vpExtX; s.vpExtY = vpExtY
            s.world = world
            s.pen = pen; s.brush = brush; s.font = font
            s.textColor = textColor; s.bkColor = bkColor; s.bkMode = bkMode
            s.polyFill = polyFill; s.textAlign = textAlign
            s.arcDirection = arcDirection; s.clipLevel = clipLevel
            return s
        }
    }

    private sealed interface Op {
        data class M(val x: Float, val y: Float) : Op
        data class L(val x: Float, val y: Float) : Op
        data class C(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val x: Float, val y: Float) : Op
        data object Z : Op
    }

    private class DibImage(val png: ByteArray, val w: Int, val h: Int)

    // ------------------------------------------------------------ player

    private class Player(
        private val cs: PDPageContentStream,
        private val document: PDDocument,
        private val b: ByteArray,
        private val x0: Float,
        private val originYPdf: Float,
        private val boxW: Float,
        private val boxH: Float
    ) {
        private var state = DcState()
        private val objects = HashMap<Int, Any>()
        private val dcStack = ArrayList<DcState>()
        private var pdfClipSaves = 0
        private var fit: Ctm = Ctm.IDENTITY
        private val pathOps = ArrayList<Op>()
        private var inPath = false
        private var curX = 0f
        private var curY = 0f
        private var subStartX = 0f
        private var subStartY = 0f
        private var dibCounter = 0
        private var hasCurrent = false

        fun play(kind: Kind) {
            val device0 = scanInitialRect(kind)
            val bw = (device0[2] - device0[0]).takeIf { it != 0f } ?: 1f
            val bh = (device0[3] - device0[1]).takeIf { it != 0f } ?: 1f
            val sx = boxW / bw
            val sy = boxH / bh
            fit = Ctm(sx, 0f, 0f, sy, -device0[0] * sx, -device0[1] * sy)
            state.winOrgX = device0[0]; state.winOrgY = device0[1]
            state.winExtX = bw; state.winExtY = bh
            state.vpOrgX = device0[0]; state.vpOrgY = device0[1]
            state.vpExtX = bw; state.vpExtY = bh
            when (kind) {
                Kind.EMF -> playEmf()
                Kind.WMF -> playWmf()
            }
        }

        fun releaseClipSaves() {
            while (pdfClipSaves > 0) {
                cs.restoreGraphicsState()
                pdfClipSaves--
            }
        }

        // -------------------------------------------------------- transforms

        private fun ctmOf(s: DcState): Ctm {
            val (wsx, wsy) = when (s.mapMode) {
                1 -> 1f to 1f // MM_TEXT: extents ignored, origins still offset
                7 -> { // MM_ISOTROPIC: uniform scale from the smaller ratio
                    val ax = if (s.winExtX != 0f) s.vpExtX / s.winExtX else 1f
                    val ay = if (s.winExtY != 0f) s.vpExtY / s.winExtY else 1f
                    val sc = min(abs(ax), abs(ay))
                    sc to sc
                }
                else -> {
                    val ax = if (s.winExtX != 0f) s.vpExtX / s.winExtX else 1f
                    val ay = if (s.winExtY != 0f) s.vpExtY / s.winExtY else 1f
                    ax to ay
                }
            }
            val mapping = Ctm(
                wsx, 0f, 0f, wsy,
                s.vpOrgX - s.winOrgX * wsx,
                s.vpOrgY - s.winOrgY * wsy
            )
            val logicalToDevice = (s.world ?: Ctm.IDENTITY).then(mapping)
            return logicalToDevice.then(fit)
        }

        private fun pdfX(localX: Float) = x0 + localX
        private fun pdfY(localY: Float) = originYPdf - localY

        private fun rgbOf(colorRef: Int): FloatArray = floatArrayOf(
            (colorRef and 0xFF) / 255f,
            ((colorRef shr 8) and 0xFF) / 255f,
            ((colorRef shr 16) and 0xFF) / 255f
        )

        // -------------------------------------------------------- initial rect scan

        /**
         * The device-space rectangle the metafile's first window definition
         * describes (falling back to header bounds), used to fit the drawing
         * into the target box.
         */
        private fun scanInitialRect(kind: Kind): FloatArray {
            val header = headerBounds(b, kind)
            var orgX: Float? = null
            var orgY: Float? = null
            var extX: Float? = null
            var extY: Float? = null
            when (kind) {
                Kind.EMF -> {
                    var off = 0
                    var guard = 0
                    while (off + 8 <= b.size && guard++ < 512) {
                        val type = u32At(b, off).toInt()
                        val size = u32At(b, off + 4).toInt()
                        if (size < 8) break
                        when (type) {
                            9 -> if (extX == null) {
                                extX = i32At(b, off + 8).toFloat(); extY = i32At(b, off + 12).toFloat()
                            }
                            10 -> if (orgX == null) {
                                orgX = i32At(b, off + 8).toFloat(); orgY = i32At(b, off + 12).toFloat()
                            }
                        }
                        if (extX != null && orgX != null) break
                        off += size
                    }
                }
                Kind.WMF -> {
                    var off = if (b.size >= 4 && b[0] == 0xCD.toByte()) 22 else 18
                    var guard = 0
                    while (off + 6 <= b.size && guard++ < 512) {
                        val words = u32At(b, off).toInt()
                        val bytes = words * 2
                        if (bytes < 6) break
                        when (u16At(b, off + 4)) {
                            0x020C -> if (extX == null) { // SetWindowExt: cy, cx
                                extY = i16At(b, off + 6).toFloat(); extX = i16At(b, off + 8).toFloat()
                            }
                            0x020B -> if (orgX == null) { // SetWindowOrg: y, x
                                orgY = i16At(b, off + 6).toFloat(); orgX = i16At(b, off + 8).toFloat()
                            }
                        }
                        if (extX != null && orgX != null) break
                        off += bytes
                    }
                }
            }
            val left = orgX ?: header?.get(0) ?: 0f
            val top = orgY ?: header?.get(1) ?: 0f
            val width = extX ?: header?.let { it[2] - it[0] } ?: 0f
            val height = extY ?: header?.let { it[3] - it[1] } ?: 0f
            return floatArrayOf(left, top, left + width, top + height)
        }

        // -------------------------------------------------------- DC stack & clip

        private fun saveDc() {
            dcStack.add(state.copy())
        }

        private fun restoreDc(level: Int) {
            if (dcStack.isEmpty()) return
            val pops = if (level < 0) 1 else level.coerceAtLeast(1)
            var snapshot: DcState? = null
            var popsDone = 0
            val popsTotal = minOf(pops, dcStack.size)
            while (popsDone < popsTotal) {
                snapshot = dcStack.removeAt(dcStack.lastIndex)
                popsDone++
            }
            val snap = snapshot
            if (snap != null) {
                state = snap
                while (pdfClipSaves > snap.clipLevel) {
                    runCatching { cs.restoreGraphicsState() }
                    pdfClipSaves--
                }
            }
        }

        private fun intersectClipRect(x1: Float, y1: Float, x2: Float, y2: Float) {
            val m = ctmOf(state)
            val ax = min(x1, x2); val ay = min(y1, y2)
            val bx = max(x1, x2); val by = max(y1, y2)
            val corners = listOf(
                m.mapX(ax, ay) to m.mapY(ax, ay),
                m.mapX(ax, by) to m.mapY(ax, by),
                m.mapX(bx, ay) to m.mapY(bx, ay),
                m.mapX(bx, by) to m.mapY(bx, by)
            )
            val lx0 = corners.minOf { it.first }; val lx1 = corners.maxOf { it.first }
            val ly0 = corners.minOf { it.second }; val ly1 = corners.maxOf { it.second }
            cs.saveGraphicsState()
            pdfClipSaves++
            state.clipLevel = pdfClipSaves
            cs.addRect(
                pdfX(min(lx0, lx1)),
                pdfY(max(ly0, ly1)),
                abs(lx1 - lx0),
                abs(ly1 - ly0)
            )
            cs.clip()
        }

        // -------------------------------------------------------- objects

        private fun stockObject(handle: Int): Any? {
            if (handle and Int.MIN_VALUE == 0) return null
            return when (handle and 0xFFFF) {
                0 -> Brush(0, 0xFFFFFF) // WHITE_BRUSH
                1 -> Brush(0, 0xC0C0C0) // LTGRAY_BRUSH
                2 -> Brush(0, 0x808080) // GRAY_BRUSH
                3 -> Brush(0, 0x404040) // DKGRAY_BRUSH
                4 -> Brush(0, 0x000000) // BLACK_BRUSH
                5 -> Brush(1, 0)        // NULL_BRUSH
                6 -> Pen(1f, 0, 0xFFFFFF) // WHITE_PEN
                7 -> Pen(1f, 0, 0x000000) // BLACK_PEN
                8 -> Pen(0f, 5, 0)      // NULL_PEN
                else -> null
            }
        }

        private fun selectObject(handle: Int) {
            val obj = objects[handle] ?: stockObject(handle) ?: return
            when (obj) {
                is Pen -> state.pen = obj
                is Brush -> state.brush = obj
                is FontInfo -> state.font = obj
                else -> Unit
            }
        }

        // -------------------------------------------------------- painting

        private fun emitOps(ops: List<Op>, m: Ctm) {
            var started = false
            fun ensureStarted() {
                if (!started) {
                    // A path may begin by joining the current point
                    // (AngleArc/ArcTo/Poly*To); PDF needs a moveto first.
                    cs.moveTo(pdfX(m.mapX(curX, curY)), pdfY(m.mapY(curX, curY)))
                    started = true
                }
            }
            for (op in ops) {
                when (op) {
                    is Op.M -> {
                        cs.moveTo(pdfX(m.mapX(op.x, op.y)), pdfY(m.mapY(op.x, op.y)))
                        started = true
                    }
                    is Op.L -> {
                        ensureStarted()
                        cs.lineTo(pdfX(m.mapX(op.x, op.y)), pdfY(m.mapY(op.x, op.y)))
                    }
                    is Op.C -> {
                        ensureStarted()
                        cs.curveTo(
                            pdfX(m.mapX(op.x1, op.y1)), pdfY(m.mapY(op.x1, op.y1)),
                            pdfX(m.mapX(op.x2, op.y2)), pdfY(m.mapY(op.x2, op.y2)),
                            pdfX(m.mapX(op.x, op.y)), pdfY(m.mapY(op.x, op.y))
                        )
                    }
                    Op.Z -> cs.closePath()
                }
            }
        }

        private fun penWidthPt(pen: Pen, m: Ctm): Float {
            val s = (m.scaleX() + m.scaleY()) / 2f
            val logical = if (pen.widthLogical <= 0f) 1f else pen.widthLogical
            return (logical * s).coerceIn(0.3f, 500f)
        }

        private fun penDash(pen: Pen, widthPt: Float): FloatArray? = when (pen.style) {
            1 -> floatArrayOf(4 * widthPt, 3 * widthPt)
            2 -> floatArrayOf(widthPt, 3 * widthPt)
            3 -> floatArrayOf(4 * widthPt, 3 * widthPt, widthPt, 3 * widthPt)
            4 -> floatArrayOf(4 * widthPt, 3 * widthPt, widthPt, 3 * widthPt, widthPt, 3 * widthPt)
            else -> null
        }

        /** Paints [ops] with the current pen/brush (fill and/or stroke). */
        private fun paint(ops: List<Op>, fill: Boolean, stroke: Boolean) {
            if (ops.isEmpty()) return
            val brush = state.brush
            val pen = state.pen
            val doFill = fill && brush != null && (brush.style == 0 || brush.style == 2 || brush.style == 4)
            val doStroke = stroke && pen != null && pen.style != 5
            if (!doFill && !doStroke) return
            val m = ctmOf(state)
            if (doFill) {
                emitOps(ops, m)
                val rgb = rgbOf(brush!!.color)
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                if (state.polyFill == 1) cs.fillEvenOdd() else cs.fill()
            }
            if (doStroke) {
                if (doFill) emitOps(ops, m)
                val p = pen!!
                val rgb = rgbOf(p.color)
                cs.setStrokingColor(rgb[0], rgb[1], rgb[2])
                val widthPt = penWidthPt(p, m)
                cs.setLineWidth(widthPt)
                val dash = penDash(p, widthPt)
                if (dash != null) cs.setLineDashPattern(dash, 0f)
                cs.stroke()
                if (dash != null) cs.setLineDashPattern(floatArrayOf(), 0f)
            }
        }

        /** Shapes that fill and stroke (or join the current path while recording one). */
        private fun shapeOps(ops: List<Op>) {
            if (inPath) pathOps.addAll(ops) else paint(ops, fill = true, stroke = true)
        }

        /** Open shapes that only stroke (or join the current path while recording one). */
        private fun lineOps(ops: List<Op>) {
            if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
        }

        private fun appendMove(x: Float, y: Float) {
            pathOps += Op.M(x, y)
            curX = x; curY = y; subStartX = x; subStartY = y; hasCurrent = true
            if (!inPath) {
                // Standalone move: repaint bookkeeping only; nothing emitted.
            }
        }

        // -------------------------------------------------------- geometry builders (logical coords)

        private fun rectOps(x1: Float, y1: Float, x2: Float, y2: Float): List<Op> {
            val l = min(x1, x2); val t = min(y1, y2); val r = max(x1, x2); val bo = max(y1, y2)
            return listOf(Op.M(l, t), Op.L(r, t), Op.L(r, bo), Op.L(l, bo), Op.Z)
        }

        private fun arcInto(
            out: MutableList<Op>,
            cx: Float, cy: Float, rx: Float, ry: Float,
            startAng: Float, sweep: Float
        ) {
            if (rx <= 0f || ry <= 0f || sweep == 0f) return
            val steps = maxOf(1, ceil(abs(sweep) / (PI / 2).toFloat()).toInt())
            val delta = sweep / steps
            fun px(t: Float) = cx + rx * cos(t)
            fun py(t: Float) = cy + ry * sin(t)
            fun dx(t: Float) = -rx * sin(t)
            fun dy(t: Float) = ry * cos(t)
            var theta = startAng
            val kappa = (4f / 3f) * tan(delta / 4f)
            repeat(steps) {
                val t1 = theta + delta
                out += Op.C(
                    px(theta) + kappa * dx(theta), py(theta) + kappa * dy(theta),
                    px(t1) - kappa * dx(t1), py(t1) - kappa * dy(t1),
                    px(t1), py(t1)
                )
                theta = t1
            }
        }

        private fun ellipseOps(x1: Float, y1: Float, x2: Float, y2: Float): List<Op> {
            val l = min(x1, x2); val t = min(y1, y2); val r = max(x1, x2); val bo = max(y1, y2)
            val cx = (l + r) / 2f; val cy = (t + bo) / 2f
            val rx = (r - l) / 2f; val ry = (bo - t) / 2f
            val ops = ArrayList<Op>()
            ops += Op.M(cx + rx, cy)
            arcInto(ops, cx, cy, rx, ry, 0f, (2 * PI).toFloat())
            ops += Op.Z
            return ops
        }

        private fun roundRectOps(
            x1: Float, y1: Float, x2: Float, y2: Float,
            ellipseW: Float, ellipseH: Float
        ): List<Op> {
            val l = min(x1, x2); val t = min(y1, y2); val r = max(x1, x2); val bo = max(y1, y2)
            var rx = abs(ellipseW) / 2f
            var ry = abs(ellipseH) / 2f
            rx = min(rx, (r - l) / 2f); ry = min(ry, (bo - t) / 2f)
            if (rx <= 0f || ry <= 0f) return rectOps(l, t, r, bo)
            val ops = ArrayList<Op>()
            val halfPi = (PI / 2).toFloat()
            ops += Op.M(l + rx, t)
            ops += Op.L(r - rx, t)
            arcInto(ops, r - rx, t + ry, rx, ry, -halfPi, halfPi)
            ops += Op.L(r, bo - ry)
            arcInto(ops, r - rx, bo - ry, rx, ry, 0f, halfPi)
            ops += Op.L(l + rx, bo)
            arcInto(ops, l + rx, bo - ry, rx, ry, halfPi, halfPi)
            ops += Op.L(l, t + ry)
            arcInto(ops, l + rx, t + ry, rx, ry, PI.toFloat(), halfPi)
            ops += Op.Z
            return ops
        }

        private fun arcSweep(fromAng: Float, toAng: Float): Float {
            var sweep = if (state.arcDirection == 1) fromAng - toAng else toAng - fromAng
            val twoPi = (2 * PI).toFloat()
            while (sweep <= 0f) sweep += twoPi
            return if (state.arcDirection == 1) -sweep else sweep
        }

        private fun arcOps(
            x1: Float, y1: Float, x2: Float, y2: Float,
            sx: Float, sy: Float, ex: Float, ey: Float,
            kind: Int // 0 arc, 1 chord, 2 pie
        ): List<Op> {
            val l = min(x1, x2); val t = min(y1, y2); val r = max(x1, x2); val bo = max(y1, y2)
            val cx = (l + r) / 2f; val cy = (t + bo) / 2f
            val rx = (r - l) / 2f; val ry = (bo - t) / 2f
            if (rx <= 0f || ry <= 0f) return emptyList()
            val startAng = atan2(sy - cy, sx - cx)
            val endAng = atan2(ey - cy, ex - cx)
            val sweep = arcSweep(startAng, endAng)
            val ops = ArrayList<Op>()
            val startPtX = cx + rx * cos(startAng)
            val startPtY = cy + ry * sin(startAng)
            if (kind == 2) {
                ops += Op.M(cx, cy)
                ops += Op.L(startPtX, startPtY)
            } else {
                ops += Op.M(startPtX, startPtY)
            }
            arcInto(ops, cx, cy, rx, ry, startAng, sweep)
            if (kind != 0) ops += Op.Z
            return ops
        }

        // -------------------------------------------------------- text

        private fun fontFor(bold: Boolean, italic: Boolean, family: String?): PDType1Font =
            when (family) {
                "serif" -> when {
                    bold && italic -> PDType1Font.TIMES_BOLD_ITALIC
                    bold -> PDType1Font.TIMES_BOLD
                    italic -> PDType1Font.TIMES_ITALIC
                    else -> PDType1Font.TIMES_ROMAN
                }
                "mono" -> when {
                    bold && italic -> PDType1Font.COURIER_BOLD_OBLIQUE
                    bold -> PDType1Font.COURIER_BOLD
                    italic -> PDType1Font.COURIER_OBLIQUE
                    else -> PDType1Font.COURIER
                }
                else -> when {
                    bold && italic -> PDType1Font.HELVETICA_BOLD_OBLIQUE
                    bold -> PDType1Font.HELVETICA_BOLD
                    italic -> PDType1Font.HELVETICA_OBLIQUE
                    else -> PDType1Font.HELVETICA
                }
            }

        private fun familyGuess(face: String): String? {
            val f = face.lowercase()
            return when {
                "courier" in f || "mono" in f -> "mono"
                "times" in f || "roman" in f || "serif" in f || "georgia" in f || "book" in f -> "serif"
                else -> null
            }
        }

        private fun measureText(text: String, font: PDType1Font, size: Float): Float =
            try {
                font.getStringWidth(text) / 1000f * size
            } catch (_: Exception) {
                text.length * size * 0.5f
            }

        private fun drawTextOp(textIn: String, x: Float, y: Float, opaqueOverride: Boolean? = null) {
            if (inPath) return // text is not part of a recording path in this subset
            val clean = sanitizeForStandardFont(textIn)
                .replace('\n', ' ').replace("\r", "").replace('\t', ' ')
            if (clean.isBlank()) return
            val font = state.font ?: FontInfo(-12f, 400, false, "")
            val m = ctmOf(state)
            val sizePt = abs(font.height) * m.scaleY()
            if (sizePt <= 0f) return
            val pdFont = fontFor(font.weight >= 600, font.italic, familyGuess(font.face))
            val textW = measureText(clean, pdFont, sizePt)
            val lx = m.mapX(x, y)
            val ly = m.mapY(x, y)
            val startX = when (state.textAlign and 6) {
                6 -> lx - textW / 2f
                2 -> lx - textW
                else -> lx
            }
            val baselineY = when (state.textAlign and 24) {
                24 -> ly // TA_BASELINE
                8 -> ly - sizePt * 0.2f // TA_BOTTOM
                else -> ly + sizePt * 0.8f // TA_TOP (reference point is line top)
            }
            val opaque = opaqueOverride ?: (state.bkMode == 2)
            if (opaque) {
                val rgb = rgbOf(state.bkColor)
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.addRect(
                    pdfX(startX), pdfY(baselineY + sizePt * 0.25f),
                    textW.coerceAtLeast(0f), sizePt * 1.05f
                )
                cs.fill()
            }
            try {
                cs.beginText()
                cs.setFont(pdFont, sizePt)
                val rgb = rgbOf(state.textColor)
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.newLineAtOffset(pdfX(startX), pdfY(baselineY))
                cs.showText(clean)
                cs.endText()
            } catch (_: Exception) {
                runCatching { cs.endText() }
            }
        }

        // -------------------------------------------------------- DIBs

        private fun dibToImage(infoOff: Int, bitsOff: Int, limit: Int): DibImage? {
            return try {
                if (infoOff < 0 || infoOff + 40 > b.size) return null
                val biSize = u32At(b, infoOff).toInt()
                if (biSize < 40) return null
                val width = i32At(b, infoOff + 4)
                val heightRaw = i32At(b, infoOff + 8)
                val planes = u16At(b, infoOff + 12)
                val bitCount = u16At(b, infoOff + 14)
                val compression = u32At(b, infoOff + 16).toInt()
                val clrUsed = u32At(b, infoOff + 32).toInt()
                val height = abs(heightRaw)
                if (width <= 0 || height <= 0 || width > 10000 || height > 10000) return null
                if (width.toLong() * height.toLong() > 24_000_000L) return null
                if (planes != 1) return null
                if (compression != 0 && !(compression == 3 && bitCount == 32)) return null
                if (bitCount != 1 && bitCount != 4 && bitCount != 8 && bitCount != 24 && bitCount != 32) return null
                val topDown = heightRaw < 0
                val paletteOff = infoOff + biSize
                val palEntries = when {
                    bitCount > 8 -> 0
                    clrUsed > 0 -> clrUsed
                    else -> 1 shl bitCount
                }
                if (palEntries < 0 || palEntries > 256) return null
                if (bitsOff < 0 || bitsOff >= b.size) return null
                val stride = ((width * bitCount + 31) / 32) * 4
                if (stride <= 0) return null
                val pixels = IntArray(width * height)
                fun paletteColor(idx: Int): Int {
                    val o = paletteOff + idx * 4
                    if (o + 4 > b.size) return 0xFF000000.toInt()
                    val blue = b[o].toInt() and 0xFF
                    val green = b[o + 1].toInt() and 0xFF
                    val red = b[o + 2].toInt() and 0xFF
                    return (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                }
                for (row in 0 until height) {
                    val srcRow = if (topDown) row else height - 1 - row
                    val rowOff = bitsOff + srcRow * stride
                    if (rowOff < 0 || rowOff + stride > min(limit, b.size)) return null
                    val base = row * width
                    for (col in 0 until width) {
                        pixels[base + col] = when (bitCount) {
                            24 -> {
                                val o = rowOff + col * 3
                                (0xFF shl 24) or
                                    ((b[o + 2].toInt() and 0xFF) shl 16) or
                                    ((b[o + 1].toInt() and 0xFF) shl 8) or
                                    (b[o].toInt() and 0xFF)
                            }
                            32 -> {
                                val o = rowOff + col * 4
                                (0xFF shl 24) or
                                    ((b[o + 2].toInt() and 0xFF) shl 16) or
                                    ((b[o + 1].toInt() and 0xFF) shl 8) or
                                    (b[o].toInt() and 0xFF)
                            }
                            8 -> paletteColor(b[rowOff + col].toInt() and 0xFF)
                            4 -> {
                                val byte = b[rowOff + col / 2].toInt() and 0xFF
                                paletteColor(if (col % 2 == 0) byte shr 4 else byte and 0x0F)
                            }
                            else -> { // 1bpp
                                val byte = b[rowOff + col / 8].toInt() and 0xFF
                                paletteColor((byte shr (7 - col % 8)) and 1)
                            }
                        }
                    }
                }
                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.setPixels(pixels, 0, width, 0, 0, width, height)
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                bmp.recycle()
                val png = baos.toByteArray()
                if (png.isEmpty()) null else DibImage(png, width, height)
            } catch (_: Exception) {
                null
            }
        }

        private fun dibBitsOffset(infoOff: Int): Int {
            val biSize = u32At(b, infoOff).toInt()
            val bitCount = u16At(b, infoOff + 14)
            val compression = u32At(b, infoOff + 16).toInt()
            val clrUsed = u32At(b, infoOff + 32).toInt()
            val paletteBytes = when {
                bitCount > 8 -> if (compression == 3) 12 else 0
                clrUsed > 0 -> clrUsed * 4
                else -> (1 shl bitCount) * 4
            }
            return infoOff + biSize + paletteBytes
        }

        private fun drawDib(
            infoOff: Int, bitsOff: Int, limit: Int,
            dstX: Float, dstY: Float, dstW: Float, dstH: Float,
            srcX: Float, srcY: Float, srcW: Float, srcH: Float,
            rop: Int
        ) {
            val m = ctmOf(state)
            fun fillLogical(x: Float, y: Float, w: Float, h: Float, colorRef: Int) {
                val ops = rectOps(x, y, x + w, y + h)
                val rgb = rgbOf(colorRef)
                emitOps(ops, m)
                cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                cs.fill()
            }
            if (rop == 0x00000042) { // BLACKNESS
                fillLogical(dstX, dstY, dstW, dstH, 0x000000)
                return
            }
            if (rop == 0x00FF0062) { // WHITENESS
                fillLogical(dstX, dstY, dstW, dstH, 0xFFFFFF)
                return
            }
            val image = dibToImage(infoOff, bitsOff, limit) ?: return
            val pdImage = try {
                PDImageXObject.createFromByteArray(document, image.png, "mf-dib-${dibCounter++}")
            } catch (_: Exception) {
                return
            }
            val lx0 = m.mapX(dstX, dstY); val ly0 = m.mapY(dstX, dstY)
            val lx1 = m.mapX(dstX + dstW, dstY + dstH); val ly1 = m.mapY(dstX + dstW, dstY + dstH)
            val rx0 = pdfX(min(lx0, lx1)); val rx1 = pdfX(max(lx0, lx1))
            val ryBottom = pdfY(max(ly0, ly1)); val ryTop = pdfY(min(ly0, ly1))
            val dw = rx1 - rx0
            val dh = ryTop - ryBottom
            if (dw <= 0f || dh <= 0f) return
            val sw = if (srcW <= 0f) image.w.toFloat() else srcW
            val sh = if (srcH <= 0f) image.h.toFloat() else srcH
            val visL = (srcX / image.w).coerceIn(0f, 1f)
            val visR = ((srcX + sw) / image.w).coerceIn(0f, 1f)
            val visT = (srcY / image.h).coerceIn(0f, 1f)
            val visB = ((srcY + sh) / image.h).coerceIn(0f, 1f)
            cs.saveGraphicsState()
            pdfClipSaves++
            cs.addRect(
                rx0 + dw * visL, ryBottom + dh * (1f - visB),
                (dw * (visR - visL)).coerceAtLeast(0f),
                (dh * (visB - visT)).coerceAtLeast(0f)
            )
            cs.clip()
            try {
                cs.drawImage(pdImage, rx0, ryBottom, dw, dh)
            } finally {
                cs.restoreGraphicsState()
                pdfClipSaves--
            }
        }

        // -------------------------------------------------------- EMF playback

        private fun points32(off: Int, count: Int, limit: Int): List<Pair<Float, Float>> {
            val n = count.coerceIn(0, min(65536, max(0, (limit - off) / 8)))
            val out = ArrayList<Pair<Float, Float>>(n)
            var p = off
            repeat(n) {
                out += i32At(b, p).toFloat() to i32At(b, p + 4).toFloat()
                p += 8
            }
            return out
        }

        private fun points16(off: Int, count: Int, limit: Int): List<Pair<Float, Float>> {
            val n = count.coerceIn(0, min(65536, max(0, (limit - off) / 4)))
            val out = ArrayList<Pair<Float, Float>>(n)
            var p = off
            repeat(n) {
                out += i16At(b, p).toFloat() to i16At(b, p + 2).toFloat()
                p += 4
            }
            return out
        }

        private fun polyBezierOps(pts: List<Pair<Float, Float>>, to: Boolean, close: Boolean): List<Op> {
            val ops = ArrayList<Op>()
            var i = 0
            if (!to) {
                if (pts.size < 4) return ops
                ops += Op.M(pts[0].first, pts[0].second)
                curX = pts[0].first; curY = pts[0].second
                subStartX = curX; subStartY = curY
                i = 1
            }
            while (i + 2 <= pts.lastIndex) {
                val c1 = pts[i]; val c2 = pts[i + 1]; val e = pts[i + 2]
                ops += Op.C(c1.first, c1.second, c2.first, c2.second, e.first, e.second)
                curX = e.first; curY = e.second
                i += 3
            }
            if (close) ops += Op.Z
            return ops
        }

        private fun playEmf() {
            var off = 0
            while (off + 8 <= b.size) {
                val type = u32At(b, off).toInt()
                val size = u32At(b, off + 4).toInt()
                if (size < 8) break
                val recEnd = min(off + size, b.size)
                try {
                    handleEmfRecord(type, off, recEnd)
                } catch (_: Exception) {
                    // Skip a malformed record instead of aborting the picture.
                }
                if (type == 14) break // EMR_EOF
                off += size
            }
        }

        private fun handleEmfRecord(type: Int, r: Int, recEnd: Int) {
            val p = r + 8 // payload offset
            fun rectL(o: Int) = floatArrayOf(
                i32At(b, o).toFloat(), i32At(b, o + 4).toFloat(),
                i32At(b, o + 8).toFloat(), i32At(b, o + 12).toFloat()
            )
            when (type) {
                1 -> Unit // header (already scanned)
                17 -> state.mapMode = i32At(b, p)
                9 -> {
                    state.winExtX = i32At(b, p).toFloat()
                    state.winExtY = i32At(b, p + 4).toFloat()
                }
                10 -> {
                    state.winOrgX = i32At(b, p).toFloat()
                    state.winOrgY = i32At(b, p + 4).toFloat()
                }
                11 -> {
                    state.vpExtX = i32At(b, p).toFloat()
                    state.vpExtY = i32At(b, p + 4).toFloat()
                }
                12 -> {
                    state.vpOrgX = i32At(b, p).toFloat()
                    state.vpOrgY = i32At(b, p + 4).toFloat()
                }
                18 -> state.bkMode = i32At(b, p)
                19 -> state.polyFill = i32At(b, p)
                22 -> state.textAlign = i32At(b, p)
                24 -> state.textColor = i32At(b, p) and 0xFFFFFF
                25 -> state.bkColor = i32At(b, p) and 0xFFFFFF
                27 -> { // MoveToEx
                    val x = i32At(b, p).toFloat(); val y = i32At(b, p + 4).toFloat()
                    if (inPath) appendMove(x, y)
                    curX = x; curY = y; subStartX = x; subStartY = y; hasCurrent = true
                }
                30 -> { // IntersectClipRect
                    val rc = rectL(p)
                    intersectClipRect(rc[0], rc[1], rc[2], rc[3])
                }
                31, 32 -> { // ScaleViewport/WindowExtEx: xNum, xDenom, yNum, yDenom
                    val xn = i32At(b, p).toFloat(); val xd = i32At(b, p + 4).toFloat()
                    val yn = i32At(b, p + 8).toFloat(); val yd = i32At(b, p + 12).toFloat()
                    if (type == 31) {
                        if (xd != 0f) state.vpExtX *= xn / xd
                        if (yd != 0f) state.vpExtY *= yn / yd
                    } else {
                        if (xd != 0f) state.winExtX *= xn / xd
                        if (yd != 0f) state.winExtY *= yn / yd
                    }
                }
                33 -> saveDc()
                34 -> restoreDc(i32At(b, p))
                35 -> state.world = xformAt(p)
                36 -> {
                    val xf = xformAt(p)
                    state.world = when (i32At(b, p + 24)) {
                        4 -> Ctm.IDENTITY // MWT_IDENTITY
                        2 -> xf.then(state.world ?: Ctm.IDENTITY) // LEFTMULTIPLY: new first, then current world
                        3 -> state.world?.then(xf) ?: xf // RIGHTMULTIPLY: current first, then new
                        else -> xf // MWT_SET
                    }
                }
                37 -> selectObject(i32At(b, p))
                38 -> { // CreatePen: ih, style, width POINT, color
                    objects[i32At(b, p)] = Pen(
                        i32At(b, p + 8).toFloat(),
                        i32At(b, p + 4),
                        i32At(b, p + 16) and 0xFFFFFF
                    )
                }
                39 -> { // CreateBrushIndirect: ih, style, color, hatch
                    objects[i32At(b, p)] = Brush(i32At(b, p + 4), i32At(b, p + 8) and 0xFFFFFF)
                }
                40 -> objects.remove(i32At(b, p)) // DeleteObject
                41 -> { // AngleArc: center, radius, startAngle f32, sweepAngle f32 (degrees)
                    val cx = i32At(b, p).toFloat(); val cy = i32At(b, p + 4).toFloat()
                    val rad = u32At(b, p + 8).toFloat()
                    val startDeg = Float.fromBits(i32At(b, p + 12))
                    val sweepDeg = Float.fromBits(i32At(b, p + 16))
                    val startAng = Math.toRadians(startDeg.toDouble()).toFloat()
                    val sweep = Math.toRadians(sweepDeg.toDouble()).toFloat()
                    val ops = ArrayList<Op>()
                    val sx = cx + rad * cos(startAng); val sy = cy + rad * sin(startAng)
                    if (!hasCurrent && pathOps.isEmpty()) ops += Op.M(sx, sy) else ops += Op.L(sx, sy)
                    arcInto(ops, cx, cy, rad, rad, startAng, sweep)
                    curX = ops.lastOrNull().let { endOf(it) ?: curX }
                    curY = ops.lastOrNull().let { endOfY(it) ?: curY }
                    hasCurrent = true
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
                }
                42 -> { // Ellipse
                    val rc = rectL(p)
                    shapeOps(ellipseOps(rc[0], rc[1], rc[2], rc[3]))
                }
                43 -> { // Rectangle
                    val rc = rectL(p)
                    shapeOps(rectOps(rc[0], rc[1], rc[2], rc[3]))
                }
                44 -> { // RoundRect: box + ellipse POINT (cx, cy) full size
                    val rc = rectL(p)
                    shapeOps(
                        roundRectOps(
                            rc[0], rc[1], rc[2], rc[3],
                            i32At(b, p + 16).toFloat(), i32At(b, p + 20).toFloat()
                        )
                    )
                }
                45, 46, 47 -> { // Arc / Chord / Pie: box, start pt, end pt
                    val rc = rectL(p)
                    val kind = when (type) {
                        46 -> 1
                        47 -> 2
                        else -> 0
                    }
                    val ops = arcOps(
                        rc[0], rc[1], rc[2], rc[3],
                        i32At(b, p + 16).toFloat(), i32At(b, p + 20).toFloat(),
                        i32At(b, p + 24).toFloat(), i32At(b, p + 28).toFloat(),
                        kind
                    )
                    if (type == 45) lineOps(ops) else shapeOps(ops)
                }
                55 -> { // ArcTo: box, start pt, end pt
                    val rc = rectL(p)
                    val ops = arcOps(
                        rc[0], rc[1], rc[2], rc[3],
                        i32At(b, p + 16).toFloat(), i32At(b, p + 20).toFloat(),
                        i32At(b, p + 24).toFloat(), i32At(b, p + 28).toFloat(),
                        0
                    )
                    // ArcTo joins the current point to the arc start with a line.
                    val first = ops.firstOrNull()
                    val joined = if (first is Op.M && (inPath || pathOps.isNotEmpty())) {
                        listOf(Op.L(first.x, first.y)) + ops.drop(1)
                    } else {
                        ops
                    }
                    lineOps(joined)
                    val arcEnd = ops.lastOrNull()
                    val ex = endOf(arcEnd); val ey = endOfY(arcEnd)
                    if (ex != null && ey != null) { curX = ex; curY = ey; hasCurrent = true }
                }
                54 -> { // LineTo
                    val x = i32At(b, p).toFloat(); val y = i32At(b, p + 4).toFloat()
                    if (inPath) {
                        if (pathOps.isEmpty()) pathOps += Op.M(curX, curY)
                        pathOps += Op.L(x, y)
                    } else {
                        paint(listOf(Op.M(curX, curY), Op.L(x, y)), fill = false, stroke = true)
                    }
                    curX = x; curY = y; hasCurrent = true
                }
                59 -> { // BeginPath
                    inPath = true
                    pathOps.clear()
                }
                60 -> inPath = false // EndPath
                61 -> { // CloseFigure
                    if (inPath || pathOps.isNotEmpty()) {
                        pathOps += Op.L(subStartX, subStartY)
                        pathOps += Op.Z
                    }
                }
                62 -> paint(pathOps, fill = true, stroke = false) // FillPath
                63 -> paint(pathOps, fill = true, stroke = true) // StrokeAndFillPath
                64 -> paint(pathOps, fill = false, stroke = true) // StrokePath
                68 -> { // AbortPath
                    inPath = false
                    pathOps.clear()
                }
                57 -> state.arcDirection = i32At(b, p)
                2, 5 -> { // PolyBezier / PolyBezierTo: cptl at p+16, points after bounds
                    val count = i32At(b, p + 16)
                    val pts = points32(p + 20, count, recEnd)
                    val ops = polyBezierOps(pts, to = type == 5, close = false)
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
                    if (ops.isNotEmpty()) {
                        curX = endOf(ops.last()) ?: curX
                        curY = endOfY(ops.last()) ?: curY
                        hasCurrent = true
                    }
                }
                3, 4, 6 -> { // Polygon / Polyline / PolylineTo
                    val count = i32At(b, p + 16)
                    val pts = points32(p + 20, count, recEnd)
                    val ops = ArrayList<Op>()
                    if (pts.isNotEmpty()) {
                        if (type == 6 && (inPath || pathOps.isNotEmpty())) {
                            ops += Op.L(pts[0].first, pts[0].second)
                        } else {
                            ops += Op.M(pts[0].first, pts[0].second)
                        }
                        for (i in 1 until pts.size) ops += Op.L(pts[i].first, pts[i].second)
                        if (type == 3) ops += Op.Z
                        curX = pts.last().first; curY = pts.last().second; hasCurrent = true
                        if (type != 6) { subStartX = pts[0].first; subStartY = pts[0].second }
                    }
                    if (inPath) pathOps.addAll(ops)
                    else if (type == 3) paint(ops, fill = true, stroke = true)
                    else paint(ops, fill = false, stroke = true)
                }
                7, 8 -> { // PolyPolyLine / PolyPolyPolygon
                    val nPolys = i32At(b, p + 16)
                    val countsOff = p + 24
                    var ptsOff = countsOff + nPolys * 4
                    val ops = ArrayList<Op>()
                    var ci = 0
                    while (ci < nPolys && ptsOff < recEnd) {
                        val cnt = i32At(b, countsOff + ci * 4)
                        val pts = points32(ptsOff, cnt, recEnd)
                        if (pts.isNotEmpty()) {
                            ops += Op.M(pts[0].first, pts[0].second)
                            for (i in 1 until pts.size) ops += Op.L(pts[i].first, pts[i].second)
                            if (type == 8) ops += Op.Z
                            curX = pts.last().first; curY = pts.last().second
                            subStartX = pts[0].first; subStartY = pts[0].second
                        }
                        ptsOff += cnt * 8
                        ci++
                    }
                    if (inPath) pathOps.addAll(ops)
                    else if (type == 8) paint(ops, fill = true, stroke = true)
                    else paint(ops, fill = false, stroke = true)
                }
                56 -> { // PolyDraw: cpts at p+16, POINTL[], BYTE types[]
                    val count = i32At(b, p + 16)
                    val pts = points32(p + 20, count, recEnd)
                    val typesOff = p + 20 + pts.size * 8
                    val ops = ArrayList<Op>()
                    val bez = ArrayList<Pair<Float, Float>>()
                    fun flushBez() {
                        if (bez.size == 3) {
                            ops += Op.C(
                                bez[0].first, bez[0].second,
                                bez[1].first, bez[1].second,
                                bez[2].first, bez[2].second
                            )
                            curX = bez[2].first; curY = bez[2].second
                        }
                        bez.clear()
                    }
                    for (i in pts.indices) {
                        val t = if (typesOff + i < recEnd) b[typesOff + i].toInt() and 0xFF else 1
                        val (x, y) = pts[i]
                        when {
                            t and 6 == 6 -> { // PT_MOVETO
                                flushBez()
                                ops += Op.M(x, y)
                                curX = x; curY = y; subStartX = x; subStartY = y
                            }
                            t and 4 != 0 -> { // PT_BEZIERTO
                                bez += x to y
                                if (bez.size == 3) flushBez()
                            }
                            else -> { // PT_LINETO
                                flushBez()
                                ops += Op.L(x, y)
                                curX = x; curY = y
                            }
                        }
                        if (t and 1 != 0) { // PT_CLOSEFIGURE
                            flushBez()
                            ops += Op.L(subStartX, subStartY)
                            ops += Op.Z
                            curX = subStartX; curY = subStartY
                        }
                    }
                    flushBez()
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
                }
                76, 77 -> { // BitBlt / StretchBlt
                    val offBmi = i32At(b, p + 76)
                    if (offBmi == 0) return // screen copy, no embedded DIB
                    val cxDst = i32At(b, p + 24).toFloat(); val cyDst = i32At(b, p + 28).toFloat()
                    val srcX = i32At(b, p + 36).toFloat(); val srcY = i32At(b, p + 40).toFloat()
                    val srcW = if (type == 77) i32At(b, p + 92).toFloat() else cxDst
                    val srcH = if (type == 77) i32At(b, p + 96).toFloat() else cyDst
                    drawDib(
                        r + offBmi, r + i32At(b, p + 84), recEnd,
                        i32At(b, p + 16).toFloat(), i32At(b, p + 20).toFloat(), cxDst, cyDst,
                        srcX, srcY, srcW, srcH,
                        i32At(b, p + 32)
                    )
                }
                80 -> { // SetDIBitsToDevice
                    val srcY = i32At(b, p + 28).toFloat() + i32At(b, p + 60).toFloat()
                    drawDib(
                        r + i32At(b, p + 40), r + i32At(b, p + 48), recEnd,
                        i32At(b, p + 16).toFloat(), i32At(b, p + 20).toFloat(),
                        i32At(b, p + 32).toFloat(), i32At(b, p + 64).toFloat(),
                        i32At(b, p + 24).toFloat(), srcY,
                        i32At(b, p + 32).toFloat(), i32At(b, p + 64).toFloat(),
                        0x00CC0020
                    )
                }
                81 -> { // StretchDIBits
                    drawDib(
                        r + i32At(b, p + 40), r + i32At(b, p + 48), recEnd,
                        i32At(b, p + 16).toFloat(), i32At(b, p + 20).toFloat(),
                        i32At(b, p + 64).toFloat(), i32At(b, p + 68).toFloat(),
                        i32At(b, p + 24).toFloat(), i32At(b, p + 28).toFloat(),
                        i32At(b, p + 32).toFloat(), i32At(b, p + 36).toFloat(),
                        i32At(b, p + 60)
                    )
                }
                82 -> { // ExtCreateFontIndirectW: ihFont + EXTLOGFONTW (LOGFONTW first)
                    objects[i32At(b, p)] = fontFromLogFontW(p + 4)
                }
                83, 84 -> { // ExtTextOutA/W
                    val nChars = i32At(b, p + 36)
                    val offString = i32At(b, p + 40)
                    val fOptions = i32At(b, p + 44)
                    if (nChars <= 0 || offString == 0 || fOptions and 0x10 != 0) return // glyph-index output unsupported
                    val text = if (type == 84) {
                        readUtf16(r + offString, nChars, recEnd)
                    } else {
                        readLatin1(r + offString, nChars, recEnd)
                    }
                    drawTextOp(
                        text,
                        i32At(b, p + 28).toFloat(),
                        i32At(b, p + 32).toFloat(),
                        opaqueOverride = if (fOptions and 0x02 != 0) true else null
                    )
                }
                85, 88 -> { // PolyBezier16 / PolyBezierTo16
                    val count = i32At(b, p + 16)
                    val pts = points16(p + 20, count, recEnd)
                    val ops = polyBezierOps(pts, to = type == 88, close = false)
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
                    if (ops.isNotEmpty()) {
                        curX = endOf(ops.last()) ?: curX
                        curY = endOfY(ops.last()) ?: curY
                        hasCurrent = true
                    }
                }
                86, 87, 89 -> { // Polygon16 / Polyline16 / PolylineTo16
                    val count = i32At(b, p + 16)
                    val pts = points16(p + 20, count, recEnd)
                    val ops = ArrayList<Op>()
                    if (pts.isNotEmpty()) {
                        if (type == 89 && (inPath || pathOps.isNotEmpty())) {
                            ops += Op.L(pts[0].first, pts[0].second)
                        } else {
                            ops += Op.M(pts[0].first, pts[0].second)
                        }
                        for (i in 1 until pts.size) ops += Op.L(pts[i].first, pts[i].second)
                        if (type == 86) ops += Op.Z
                        curX = pts.last().first; curY = pts.last().second; hasCurrent = true
                        if (type != 89) { subStartX = pts[0].first; subStartY = pts[0].second }
                    }
                    if (inPath) pathOps.addAll(ops)
                    else if (type == 86) paint(ops, fill = true, stroke = true)
                    else paint(ops, fill = false, stroke = true)
                }
                90, 91 -> { // PolyPolyLine16 / PolyPolyPolygon16
                    val nPolys = i32At(b, p + 16)
                    val countsOff = p + 24
                    var ptsOff = countsOff + nPolys * 4
                    val ops = ArrayList<Op>()
                    var ci = 0
                    while (ci < nPolys && ptsOff < recEnd) {
                        val cnt = i32At(b, countsOff + ci * 4)
                        val pts = points16(ptsOff, cnt, recEnd)
                        if (pts.isNotEmpty()) {
                            ops += Op.M(pts[0].first, pts[0].second)
                            for (i in 1 until pts.size) ops += Op.L(pts[i].first, pts[i].second)
                            if (type == 91) ops += Op.Z
                            curX = pts.last().first; curY = pts.last().second
                            subStartX = pts[0].first; subStartY = pts[0].second
                        }
                        ptsOff += cnt * 4
                        ci++
                    }
                    if (inPath) pathOps.addAll(ops)
                    else if (type == 91) paint(ops, fill = true, stroke = true)
                    else paint(ops, fill = false, stroke = true)
                }
                92 -> { // PolyDraw16
                    val count = i32At(b, p + 16)
                    val pts = points16(p + 20, count, recEnd)
                    val typesOff = p + 20 + pts.size * 4
                    val ops = ArrayList<Op>()
                    val bez = ArrayList<Pair<Float, Float>>()
                    fun flushBez() {
                        if (bez.size == 3) {
                            ops += Op.C(
                                bez[0].first, bez[0].second,
                                bez[1].first, bez[1].second,
                                bez[2].first, bez[2].second
                            )
                            curX = bez[2].first; curY = bez[2].second
                        }
                        bez.clear()
                    }
                    for (i in pts.indices) {
                        val t = if (typesOff + i < recEnd) b[typesOff + i].toInt() and 0xFF else 1
                        val (x, y) = pts[i]
                        when {
                            t and 6 == 6 -> { // PT_MOVETO
                                flushBez()
                                ops += Op.M(x, y)
                                curX = x; curY = y; subStartX = x; subStartY = y
                            }
                            t and 4 != 0 -> { // PT_BEZIERTO
                                bez += x to y
                                if (bez.size == 3) flushBez()
                            }
                            else -> { // PT_LINETO
                                flushBez()
                                ops += Op.L(x, y)
                                curX = x; curY = y
                            }
                        }
                        if (t and 1 != 0) { // PT_CLOSEFIGURE
                            flushBez()
                            ops += Op.L(subStartX, subStartY)
                            ops += Op.Z
                            curX = subStartX; curY = subStartY
                        }
                    }
                    flushBez()
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
                }
                93 -> { // CreateMonoBrush: no portable colour; create a null brush placeholder
                    objects[i32At(b, p)] = Brush(1, 0)
                }
                95 -> { // ExtCreatePen: ih, dwSize, offBits, cbBits, EXTLOGPEN32 (custom dash arrays approximated by style)
                    val style = i32At(b, p + 16) and 0x0F
                    val widthX = i32At(b, p + 20).toFloat()
                    val brushStyle = i32At(b, p + 24)
                    val color = i32At(b, p + 28) and 0xFFFFFF
                    objects[i32At(b, p)] = if (brushStyle == 1 || brushStyle == 3 || brushStyle == 5 || brushStyle == 6 || brushStyle == 7) {
                        Pen(widthX, 5, color) // pattern/bitmap brush pen: draw nothing
                    } else {
                        Pen(widthX, style, color)
                    }
                }
                else -> Unit // unsupported record: skip
            }
        }

        private fun xformAt(off: Int): Ctm = Ctm(
            a = Float.fromBits(i32At(b, off)),
            b = Float.fromBits(i32At(b, off + 4)),
            c = Float.fromBits(i32At(b, off + 8)),
            d = Float.fromBits(i32At(b, off + 12)),
            e = Float.fromBits(i32At(b, off + 16)),
            f = Float.fromBits(i32At(b, off + 20))
        )

        private fun endOf(op: Op?): Float? = when (op) {
            is Op.M -> op.x
            is Op.L -> op.x
            is Op.C -> op.x
            else -> null
        }

        private fun endOfY(op: Op?): Float? = when (op) {
            is Op.M -> op.y
            is Op.L -> op.y
            is Op.C -> op.y
            else -> null
        }

        private fun fontFromLogFontW(off: Int): FontInfo {
            val height = i32At(b, off).toFloat()
            val weight = i32At(b, off + 16)
            val italic = b.getOrElse(off + 20) { 0 }.toInt() != 0
            val face = readUtf16Null(off + 28, 32)
            return FontInfo(height, weight, italic, face)
        }

        private fun readUtf16(off: Int, chars: Int, limit: Int): String {
            if (off < 0 || off >= b.size) return ""
            val sb = StringBuilder()
            var i = 0
            var p = off
            while (i < chars && p + 2 <= min(limit, b.size)) {
                val ch = u16At(b, p).toChar()
                if (ch == '\u0000') break
                sb.append(ch)
                p += 2
                i++
            }
            return sb.toString()
        }

        private fun readUtf16Null(off: Int, maxChars: Int): String {
            if (off < 0 || off >= b.size) return ""
            val sb = StringBuilder()
            var i = 0
            var p = off
            while (i < maxChars && p + 2 <= b.size) {
                val ch = u16At(b, p).toChar()
                if (ch == '\u0000') break
                sb.append(ch)
                p += 2
                i++
            }
            return sb.toString()
        }

        private fun readLatin1(off: Int, chars: Int, limit: Int): String {
            if (off < 0 || off >= b.size) return ""
            val end = min(off + chars, min(limit, b.size))
            val sb = StringBuilder()
            for (p in off until end) {
                val ch = (b[p].toInt() and 0xFF).toChar()
                if (ch == '\u0000') break
                sb.append(ch)
            }
            return sb.toString()
        }

        // -------------------------------------------------------- WMF playback

        private fun playWmf() {
            var off = if (b.size >= 4 && b[0] == 0xCD.toByte() && b[1] == 0xD7.toByte()) 22 else 18
            while (off + 6 <= b.size) {
                val sizeWords = u32At(b, off).toInt()
                val bytes = sizeWords * 2
                if (bytes < 6) break
                val func = u16At(b, off + 4)
                val recEnd = min(off + bytes, b.size)
                try {
                    handleWmfRecord(func, off + 6, recEnd)
                } catch (_: Exception) {
                    // Skip a malformed record instead of aborting the picture.
                }
                if (func == 0) break // META_EOF
                off += bytes
            }
        }

        private fun handleWmfRecord(func: Int, p: Int, recEnd: Int) {
            fun rectI16(o: Int) = floatArrayOf(
                i16At(b, o).toFloat(), i16At(b, o + 2).toFloat(),
                i16At(b, o + 4).toFloat(), i16At(b, o + 6).toFloat()
            )
            when (func) {
                0x0103 -> state.mapMode = u16At(b, p) // SetMapMode
                0x0102 -> state.bkMode = u16At(b, p) // SetBkMode
                0x0106 -> state.polyFill = u16At(b, p) // SetPolyFillMode
                0x012E -> state.textAlign = u16At(b, p) // SetTextAlign
                0x0201 -> state.bkColor = i32At(b, p) and 0xFFFFFF // SetBkColor
                0x0209 -> state.textColor = i32At(b, p) and 0xFFFFFF // SetTextColor
                0x020B -> { // SetWindowOrg: y, x
                    state.winOrgY = i16At(b, p).toFloat()
                    state.winOrgX = i16At(b, p + 2).toFloat()
                }
                0x020C -> { // SetWindowExt: cy, cx
                    state.winExtY = i16At(b, p).toFloat()
                    state.winExtX = i16At(b, p + 2).toFloat()
                }
                0x020D -> { // SetViewportOrg: y, x
                    state.vpOrgY = i16At(b, p).toFloat()
                    state.vpOrgX = i16At(b, p + 2).toFloat()
                }
                0x020E -> { // SetViewportExt: cy, cx
                    state.vpExtY = i16At(b, p).toFloat()
                    state.vpExtX = i16At(b, p + 2).toFloat()
                }
                0x020F -> { // OffsetWindowOrg: y, x
                    state.winOrgY += i16At(b, p).toFloat()
                    state.winOrgX += i16At(b, p + 2).toFloat()
                }
                0x0211 -> { // OffsetViewportOrg: y, x
                    state.vpOrgY += i16At(b, p).toFloat()
                    state.vpOrgX += i16At(b, p + 2).toFloat()
                }
                0x001E -> saveDc() // SaveDC
                0x0127 -> { // RestoreDC: level word (0xFFFF = most recent)
                    val level = u16At(b, p)
                    restoreDc(if (level == 0xFFFF) -1 else level)
                }
                0x0416 -> { // IntersectClipRect: bottom, right, top, left
                    val rc = rectI16(p)
                    intersectClipRect(rc[3], rc[2], rc[1], rc[0])
                }
                0x0214 -> { // MoveTo: y, x
                    val x = i16At(b, p + 2).toFloat(); val y = i16At(b, p).toFloat()
                    if (inPath) appendMove(x, y)
                    curX = x; curY = y; subStartX = x; subStartY = y; hasCurrent = true
                }
                0x0213 -> { // LineTo: y, x
                    val x = i16At(b, p + 2).toFloat(); val y = i16At(b, p).toFloat()
                    if (inPath) {
                        if (pathOps.isEmpty()) pathOps += Op.M(curX, curY)
                        pathOps += Op.L(x, y)
                    } else {
                        paint(listOf(Op.M(curX, curY), Op.L(x, y)), fill = false, stroke = true)
                    }
                    curX = x; curY = y; hasCurrent = true
                }
                0x0325 -> { // Polyline: count, points (x, y)
                    val count = u16At(b, p)
                    val pts = points16wmf(p + 2, count, recEnd)
                    paintPoly(pts, closed = false)
                }
                0x0324 -> { // Polygon
                    val count = u16At(b, p)
                    val pts = points16wmf(p + 2, count, recEnd)
                    paintPoly(pts, closed = true)
                }
                0x0538 -> { // PolyPolygon: nPolys, counts[], points
                    val nPolys = u16At(b, p)
                    var ptsOff = p + 2 + nPolys * 2
                    val ops = ArrayList<Op>()
                    var ci = 0
                    while (ci < nPolys && ptsOff < recEnd) {
                        val cnt = u16At(b, p + 2 + ci * 2)
                        val pts = points16wmf(ptsOff, cnt, recEnd)
                        if (pts.isNotEmpty()) {
                            ops += Op.M(pts[0].first, pts[0].second)
                            for (i in 1 until pts.size) ops += Op.L(pts[i].first, pts[i].second)
                            ops += Op.Z
                            curX = pts.last().first; curY = pts.last().second
                            subStartX = pts[0].first; subStartY = pts[0].second
                        }
                        ptsOff += cnt * 4
                        ci++
                    }
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = true, stroke = true)
                }
                0x0805, 0x0806 -> { // PolyBezier / PolyBezierTo (late WMF)
                    val count = u16At(b, p)
                    val pts = points16wmf(p + 2, count, recEnd)
                    val ops = polyBezierOps(pts, to = func == 0x0806, close = false)
                    if (inPath) pathOps.addAll(ops) else paint(ops, fill = false, stroke = true)
                    if (ops.isNotEmpty()) {
                        curX = endOf(ops.last()) ?: curX
                        curY = endOfY(ops.last()) ?: curY
                        hasCurrent = true
                    }
                }
                0x0418 -> { // Ellipse: bottom, right, top, left
                    val rc = rectI16(p)
                    shapeOps(ellipseOps(rc[3], rc[2], rc[1], rc[0]))
                }
                0x041B -> { // Rectangle
                    val rc = rectI16(p)
                    shapeOps(rectOps(rc[3], rc[2], rc[1], rc[0]))
                }
                0x061C -> { // RoundRect: heightEll, widthEll, bottom, right, top, left
                    val rc = rectI16(p + 4)
                    shapeOps(
                        roundRectOps(
                            rc[3], rc[2], rc[1], rc[0],
                            i16At(b, p + 2).toFloat(), i16At(b, p).toFloat()
                        )
                    )
                }
                0x0817, 0x0830, 0x081A -> { // Arc / Chord / Pie
                    // [yEnd, xEnd, yStart, xStart, bottom, right, top, left]
                    val kind = when (func) {
                        0x0830 -> 1
                        0x081A -> 2
                        else -> 0
                    }
                    val rc = rectI16(p + 8)
                    val ops = arcOps(
                        rc[3], rc[2], rc[1], rc[0],
                        i16At(b, p + 6).toFloat(), i16At(b, p + 4).toFloat(),
                        i16At(b, p + 2).toFloat(), i16At(b, p).toFloat(),
                        kind
                    )
                    if (func == 0x0817) lineOps(ops) else shapeOps(ops)
                }
                0x061D -> { // PatBlt: rop u32, height, width, y, x
                    val rop = i32At(b, p)
                    if (rop == 0x00F00021) { // PATCOPY
                        val h = i16At(b, p + 4).toFloat()
                        val w = i16At(b, p + 6).toFloat()
                        val y = i16At(b, p + 8).toFloat()
                        val x = i16At(b, p + 10).toFloat()
                        paint(rectOps(x, y, x + w, y + h), fill = true, stroke = false)
                    }
                }
                0x02FA -> { // CreatePenIndirect: style u16, width POINT, color u32; handle = next index
                    val handle = nextWmfHandle()
                    objects[handle] = Pen(
                        i16At(b, p + 2).toFloat(),
                        u16At(b, p),
                        i32At(b, p + 6) and 0xFFFFFF
                    )
                }
                0x02FC, 0x00F8 -> { // CreateBrushIndirect / CreateBrush: style, color, hatch
                    val handle = nextWmfHandle()
                    objects[handle] = Brush(u16At(b, p), i32At(b, p + 2) and 0xFFFFFF)
                }
                0x01F9 -> { // CreatePatternBrush: unsupported pattern; null brush placeholder
                    objects[nextWmfHandle()] = Brush(1, 0)
                }
                0x02FB -> { // CreateFontIndirect (ANSI LOGFONT, 50 bytes)
                    val handle = nextWmfHandle()
                    objects[handle] = FontInfo(
                        height = i16At(b, p).toFloat(),
                        weight = i16At(b, p + 8),
                        italic = b.getOrElse(p + 10) { 0 }.toInt() != 0,
                        face = readLatin1(p + 18, 32, recEnd)
                    )
                }
                0x012D -> selectObject(u16At(b, p)) // SelectObject(index)
                0x01F0 -> objects.remove(u16At(b, p)) // DeleteObject(index)
                0x0521 -> { // TextOut: count, string bytes (padded), then y, x
                    val count = u16At(b, p)
                    val strOff = p + 2
                    val afterStr = strOff + ((count + 1) / 2) * 2
                    val y = i16At(b, afterStr).toFloat()
                    val x = i16At(b, afterStr + 2).toFloat()
                    drawTextOp(readLatin1(strOff, count, recEnd), x, y)
                }
                0x0A32 -> { // ExtTextOut: y, x, count, options, [rect], string, [dx]
                    val count = u16At(b, p + 4)
                    val options = u16At(b, p + 6)
                    if (options and 0x10 == 0 && count > 0) {
                        val hasRect = options and (0x02 or 0x04) != 0
                        val strOff = p + 8 + if (hasRect) 8 else 0
                        drawTextOp(
                            readLatin1(strOff, count, recEnd),
                            i16At(b, p + 2).toFloat(),
                            i16At(b, p).toFloat(),
                            opaqueOverride = if (options and 0x02 != 0) true else null
                        )
                    }
                }
                0x0F43 -> { // StretchDIB: rop, usage, cySrc, cxSrc, ySrc, xSrc, cyDst, cxDst, yDst, xDst, then BITMAPINFO
                    val infoOff = p + 22
                    drawDib(
                        infoOff, dibBitsOffset(infoOff), recEnd,
                        i16At(b, p + 20).toFloat(), i16At(b, p + 18).toFloat(),
                        i16At(b, p + 16).toFloat(), i16At(b, p + 14).toFloat(),
                        i16At(b, p + 12).toFloat(), i16At(b, p + 10).toFloat(),
                        i16At(b, p + 8).toFloat(), i16At(b, p + 6).toFloat(),
                        i32At(b, p)
                    )
                }
                0x0B41 -> { // DIBStretchBlt: rop, cySrc, cxSrc, ySrc, xSrc, cyDst, cxDst, yDst, xDst, BITMAPINFO
                    val infoOff = p + 20
                    drawDib(
                        infoOff, dibBitsOffset(infoOff), recEnd,
                        i16At(b, p + 18).toFloat(), i16At(b, p + 16).toFloat(),
                        i16At(b, p + 14).toFloat(), i16At(b, p + 12).toFloat(),
                        i16At(b, p + 10).toFloat(), i16At(b, p + 8).toFloat(),
                        i16At(b, p + 6).toFloat(), i16At(b, p + 4).toFloat(),
                        i32At(b, p)
                    )
                }
                0x0D33 -> { // SetDIBToDevice: usage, cScans, startScan, ySrc, xSrc, cyDst, cxDst, yDst, xDst, BITMAPINFO
                    val infoOff = p + 18
                    drawDib(
                        infoOff, dibBitsOffset(infoOff), recEnd,
                        i16At(b, p + 16).toFloat(), i16At(b, p + 14).toFloat(),
                        i16At(b, p + 12).toFloat(), i16At(b, p + 10).toFloat(),
                        i16At(b, p + 8).toFloat(),
                        i16At(b, p + 6).toFloat() + i16At(b, p + 4).toFloat(),
                        i16At(b, p + 12).toFloat(), i16At(b, p + 2).toFloat(),
                        0x00CC0020
                    )
                }
                0x0940 -> { // DIBBitBlt: rop, ySrc, xSrc, cyDst, cxDst, yDst, xDst, BITMAPINFO
                    if (recEnd - p > 20) { // embedded DIB present
                        val infoOff = p + 16
                        drawDib(
                            infoOff, dibBitsOffset(infoOff), recEnd,
                            i16At(b, p + 14).toFloat(), i16At(b, p + 12).toFloat(),
                            i16At(b, p + 10).toFloat(), i16At(b, p + 8).toFloat(),
                            i16At(b, p + 6).toFloat(), i16At(b, p + 4).toFloat(),
                            i16At(b, p + 10).toFloat(), i16At(b, p + 8).toFloat(),
                            i32At(b, p)
                        )
                    }
                }
                0x041F -> { // SetPixel: color, y, x
                    val x = i16At(b, p + 6).toFloat(); val y = i16At(b, p + 4).toFloat()
                    val rgb = rgbOf(i32At(b, p) and 0xFFFFFF)
                    emitOps(rectOps(x, y, x + 1f, y + 1f), ctmOf(state))
                    cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2])
                    cs.fill()
                }
                else -> Unit // unsupported record: skip
            }
        }

        /** WMF object handles are implicit: created objects take the next free index. */
        private fun nextWmfHandle(): Int {
            // Wine fills the first free slot, so a deleted index is reused
            // by the next created object (matching the file's SelectObject).
            var handle = 0
            while (objects.containsKey(handle)) handle++
            // Reserve the slot so the following creation gets the next index;
            // the caller stores the object immediately after.
            objects[handle] = Brush(1, 0)
            return handle
        }

        private fun paintPoly(pts: List<Pair<Float, Float>>, closed: Boolean) {
            if (pts.isEmpty()) return
            val ops = ArrayList<Op>()
            ops += Op.M(pts[0].first, pts[0].second)
            for (i in 1 until pts.size) ops += Op.L(pts[i].first, pts[i].second)
            if (closed) ops += Op.Z
            curX = pts.last().first; curY = pts.last().second
            subStartX = pts[0].first; subStartY = pts[0].second
            if (inPath) pathOps.addAll(ops)
            else if (closed) paint(ops, fill = true, stroke = true)
            else paint(ops, fill = false, stroke = true)
        }

        private fun points16wmf(off: Int, count: Int, limit: Int): List<Pair<Float, Float>> =
            points16(off, count, limit)
    }
}
