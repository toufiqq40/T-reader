package com.treader.pdf.office

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Evaluates ECMA-376 preset geometry definitions (see [PRESET_GEOMETRIES]) for a
 * shape box of [w] x [h] points: adjustment values and guide formulas are
 * resolved per instance, then the path is walked into [PathSeg]s in normalized
 * 0..1 box coordinates (the same convention as custom geometry), with
 * quadratic beziers elevated and elliptical arcTo segments converted to cubics.
 *
 * Instance adjustments are the raw avLst values as written in the file, keyed by
 * guide name. Preset adjustment slots (named "adj" or "adjN" in the definition)
 * are matched by name first, then by ordinal (instance "adj1" fills the first
 * slot, and so on), mirroring how PowerPoint/LibreOffice map them.
 *
 * Returns null for geometries without an embedded definition so the caller can
 * fall back to its hand-coded presets.
 */
internal object PresetGeometry {

    private val ALIASES = mapOf("isoTriangle" to "triangle")

    /** Radians per 60000th of a degree (the DrawingML angle unit). */
    private val DEG60000 = (PI / 180.0 / 60000.0).toFloat()

    fun segs(geometry: String, adjs: Map<String, Float>, w: Float, h: Float): List<PathSeg>? {
        if (w <= 0f || h <= 0f) return null
        val def = PRESET_GEOMETRIES[geometry]
            ?: ALIASES[geometry]?.let { PRESET_GEOMETRIES[it] }
            ?: return null
        return try {
            val out = Evaluator(def, adjs, w, h).run()
            if (out.isEmpty() || out.any { !it.allFinite() }) null else out
        } catch (_: Exception) {
            null
        }
    }

    private fun PathSeg.allFinite(): Boolean = when (this) {
        is PathSeg.MoveTo -> x.isFinite() && y.isFinite()
        is PathSeg.LineTo -> x.isFinite() && y.isFinite()
        is PathSeg.CurveTo ->
            x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite() &&
                x.isFinite() && y.isFinite()
        PathSeg.Close -> true
    }

    private class Evaluator(
        private val def: PresetGeomDef,
        adjs: Map<String, Float>,
        private val w: Float,
        private val h: Float
    ) {
        private val values = HashMap<String, Float>()

        init {
            values["w"] = w
            values["h"] = h
            val ss = minOf(w, h)
            values["ss"] = ss
            // Predefined guide variables every preset definition may reference.
            values["l"] = 0f
            values["t"] = 0f
            values["r"] = w
            values["b"] = h
            values["hc"] = w / 2f
            values["vc"] = h / 2f
            values["wd2"] = w / 2f; values["hd2"] = h / 2f
            values["wd3"] = w / 3f; values["hd3"] = h / 3f
            values["wd4"] = w / 4f; values["hd4"] = h / 4f
            values["wd6"] = w / 6f; values["hd6"] = h / 6f
            values["wd8"] = w / 8f; values["hd8"] = h / 8f
            values["wd16"] = w / 16f; values["hd16"] = h / 16f
            values["wd32"] = w / 32f; values["hd32"] = h / 32f
            values["ssd2"] = ss / 2f; values["ssd4"] = ss / 4f
            values["ssd6"] = ss / 6f; values["ssd8"] = ss / 8f
            values["ssd16"] = ss / 16f; values["ssd32"] = ss / 32f
            // Angle constants in 60000ths of a degree.
            values["cd1"] = 21600000f
            values["cd2"] = 10800000f
            values["cd4"] = 5400000f
            values["cd8"] = 2700000f
            // User-visible adjustment slots, in definition order.
            val slotOrdinal = def.avLst.map { it.first }
                .filter { isAdjustName(it) }
                .withIndex()
                .associate { (i, name) -> name to i }
            for ((name, fmla) in def.avLst) {
                if (name == "w" || name == "h" || name == "ss") continue
                val ord = slotOrdinal[name]
                val override = adjs[name] ?: ord?.let { adjs["adj${it + 1}"] }
                val value = override ?: evalFormula(fmla)
                val clean = if (value.isFinite()) value else 0f
                values[name] = clean
                if (ord != null) values["adj${ord + 1}"] = clean
            }
            for ((name, fmla) in def.guides) {
                if (name == "w" || name == "h" || name == "ss") continue
                val value = evalFormula(fmla)
                values[name] = if (value.isFinite()) value else 0f
            }
        }

        private fun isAdjustName(name: String): Boolean =
            name == "adj" || (name.startsWith("adj") && name.drop(3).toIntOrNull() != null)

        /** Variable lookup, including digit-prefixed multiples like "3cd4" (= 3 * cd4). */
        private fun lookupVar(token: String): Float? {
            values[token]?.let { return it }
            val split = token.takeWhile { it.isDigit() }.length
            if (split > 0 && split < token.length) {
                val mult = token.substring(0, split).toFloatOrNull()
                val base = values[token.substring(split)]
                if (mult != null && base != null) return mult * base
            }
            return null
        }

        /** Resolves a path token (guide name, number, or inline formula) to points. */
        private fun resolve(token: String): Float {
            lookupVar(token)?.let { return it }
            token.toFloatOrNull()?.let { return it }
            return evalFormula(token)
        }

        fun run(): List<PathSeg> {
            val out = ArrayList<PathSeg>()
            var curX = 0f
            var curY = 0f
            var startX = 0f
            var startY = 0f
            fun nx(x: Float) = x / w
            fun ny(y: Float) = y / h

            for ((op, args) in def.path) {
                when (op) {
                    "moveTo" -> {
                        var i = 0
                        while (i + 1 < args.size) {
                            val x = resolve(args[i])
                            val y = resolve(args[i + 1])
                            if (i == 0) {
                                out += PathSeg.MoveTo(nx(x), ny(y))
                                startX = x; startY = y
                            } else {
                                out += PathSeg.LineTo(nx(x), ny(y))
                            }
                            curX = x; curY = y
                            i += 2
                        }
                    }
                    "lnTo" -> {
                        var i = 0
                        while (i + 1 < args.size) {
                            val x = resolve(args[i])
                            val y = resolve(args[i + 1])
                            out += PathSeg.LineTo(nx(x), ny(y))
                            curX = x; curY = y
                            i += 2
                        }
                    }
                    "quadBezTo" -> {
                        var i = 0
                        while (i + 3 < args.size) {
                            val qx = resolve(args[i]); val qy = resolve(args[i + 1])
                            val ex = resolve(args[i + 2]); val ey = resolve(args[i + 3])
                            val c1x = curX + (qx - curX) * 2f / 3f
                            val c1y = curY + (qy - curY) * 2f / 3f
                            val c2x = ex + (qx - ex) * 2f / 3f
                            val c2y = ey + (qy - ey) * 2f / 3f
                            out += PathSeg.CurveTo(nx(c1x), ny(c1y), nx(c2x), ny(c2y), nx(ex), ny(ey))
                            curX = ex; curY = ey
                            i += 4
                        }
                    }
                    "cubicBezTo" -> {
                        var i = 0
                        while (i + 5 < args.size) {
                            val c1x = resolve(args[i]); val c1y = resolve(args[i + 1])
                            val c2x = resolve(args[i + 2]); val c2y = resolve(args[i + 3])
                            val ex = resolve(args[i + 4]); val ey = resolve(args[i + 5])
                            out += PathSeg.CurveTo(nx(c1x), ny(c1y), nx(c2x), ny(c2y), nx(ex), ny(ey))
                            curX = ex; curY = ey
                            i += 6
                        }
                    }
                    "arcTo" -> {
                        if (args.size >= 4) {
                            val rx = abs(resolve(args[0]))
                            val ry = abs(resolve(args[1]))
                            val start = resolve(args[2]) * DEG60000
                            val sweep = resolve(args[3]) * DEG60000
                            val end = ellipseArc(out, rx, ry, start, sweep, curX, curY, ::nx, ::ny)
                            curX = end.first; curY = end.second
                        }
                    }
                    "close" -> {
                        out += PathSeg.Close
                        curX = startX; curY = startY
                    }
                }
            }
            return out
        }

        /** Appends cubic segments for the elliptical arc from the current point; returns the arc end. */
        private fun ellipseArc(
            out: MutableList<PathSeg>,
            rx: Float,
            ry: Float,
            startAng: Float,
            sweep: Float,
            curX: Float,
            curY: Float,
            nx: (Float) -> Float,
            ny: (Float) -> Float
        ): Pair<Float, Float> {
            if (rx <= 0f || ry <= 0f || sweep == 0f) return curX to curY
            val cx = curX - rx * cos(startAng)
            val cy = curY - ry * sin(startAng)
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
                val x0 = px(theta); val y0 = py(theta)
                val x1 = px(t1); val y1 = py(t1)
                out += PathSeg.CurveTo(
                    nx(x0 + kappa * dx(theta)), ny(y0 + kappa * dy(theta)),
                    nx(x1 - kappa * dx(t1)), ny(y1 - kappa * dy(t1)),
                    nx(x1), ny(y1)
                )
                theta = t1
            }
            return px(theta) to py(theta)
        }

        // ------------------------------------------------------------ formulas

        /**
         * Evaluates a prefix guide formula. The muldiv and plusminus operators
         * take 2 or 3 operands; the parse chosen is the first that consumes the
         * whole token stream (the same unambiguity rule the format relies on).
         */
        private fun evalFormula(fmla: String): Float {
            val tokens = fmla.trim().split(WHITESPACE).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return 0f
            val parses = parseExprs(tokens, 0)
            val picked = parses.firstOrNull { it.second == tokens.size }?.first
                ?: parses.firstOrNull()?.first
                ?: return 0f
            return if (picked.isFinite()) picked else 0f
        }

        private fun parseExprs(t: List<String>, pos: Int): List<Pair<Float, Int>> {
            if (pos > t.lastIndex) return emptyList()
            val tok = t[pos]
            fun sub(p: Int) = parseExprs(t, p)
            val out: List<Pair<Float, Int>> = when (tok) {
                "val" -> {
                    val n = t.getOrNull(pos + 1)?.toFloatOrNull() ?: return emptyList()
                    listOf(n to pos + 2)
                }
                "abs" -> sub(pos + 1).map { (a, p) -> abs(a) to p }
                "sqrt" -> sub(pos + 1).map { (a, p) -> sqrt(a.coerceAtLeast(0f)) to p }
                "+-", "*/" -> {
                    val acc = ArrayList<Pair<Float, Int>>()
                    for ((a, p1) in sub(pos + 1)) {
                        for ((b, p2) in sub(p1)) {
                            for ((c, p3) in sub(p2)) {
                                acc += combine(tok, a, b, c) to p3
                            }
                            acc += combine(tok, a, b, null) to p2
                        }
                    }
                    acc
                }
                "+/" -> triple(t, pos) { a, b, c -> if (c == 0f) 0f else (a + b) / c }
                "?:" , "ifelse" -> triple(t, pos) { a, b, c -> if (a != 0f) b else c }
                // pin lo val hi: clamp the value into [lo, hi].
                "pin" -> triple(t, pos) { lo, v, hi -> if (v < lo) lo else if (v > hi) hi else v }
                "mod" -> triple(t, pos) { a, b, c -> sqrt(a * a + b * b + c * c) }
                "cat2" -> triple(t, pos) { a, b, c ->
                    val d = sqrt(b * b + c * c)
                    if (d == 0f) 0f else a * b / d
                }
                "sat2" -> triple(t, pos) { a, b, c ->
                    val d = sqrt(b * b + c * c)
                    if (d == 0f) 0f else a * c / d
                }
                "at2" -> binary(t, pos) { a, b -> atan2(b, a) * (180f / PI.toFloat()) * 60000f }
                "sin" -> binary(t, pos) { s, ang -> s * sin(ang * DEG60000) }
                "cos" -> binary(t, pos) { s, ang -> s * cos(ang * DEG60000) }
                "tan" -> binary(t, pos) { s, ang -> s * tan(ang * DEG60000) }
                "min" -> binary(t, pos) { a, b -> minOf(a, b) }
                "max" -> binary(t, pos) { a, b -> maxOf(a, b) }
                "+" -> binary(t, pos) { a, b -> a + b }
                "-" -> binary(t, pos) { a, b -> a - b }
                "*" -> binary(t, pos) { a, b -> a * b }
                "/" -> binary(t, pos) { a, b -> if (b == 0f) 0f else a / b }
                "mid" -> binary(t, pos) { a, b -> (a + b) / 2f }
                else -> {
                    val v = lookupVar(tok) ?: tok.toFloatOrNull() ?: return emptyList()
                    listOf(v to pos + 1)
                }
            }
            // Bound the search on pathological formulas; the format's own
            // formulas are tiny and unambiguous.
            return if (out.size > 256) out.subList(0, 256) else out
        }

        private fun combine(op: String, a: Float, b: Float, c: Float?): Float =
            if (op == "+-") {
                if (c == null) a - b else a + b - c
            } else {
                if (c == null) a * b else if (c == 0f) 0f else a * b / c
            }

        private fun binary(
            t: List<String>, pos: Int,
            f: (Float, Float) -> Float
        ): List<Pair<Float, Int>> {
            val out = ArrayList<Pair<Float, Int>>()
            for ((a, p1) in parseExprs(t, pos + 1)) {
                for ((b, p2) in parseExprs(t, p1)) {
                    out += f(a, b) to p2
                }
            }
            return out
        }

        private fun triple(
            t: List<String>, pos: Int,
            f: (Float, Float, Float) -> Float
        ): List<Pair<Float, Int>> {
            val out = ArrayList<Pair<Float, Int>>()
            for ((a, p1) in parseExprs(t, pos + 1)) {
                for ((b, p2) in parseExprs(t, p1)) {
                    for ((c, p3) in parseExprs(t, p2)) {
                        out += f(a, b, c) to p3
                    }
                }
            }
            return out
        }

        private companion object {
            val WHITESPACE = Regex("\\s+")
        }
    }
}
