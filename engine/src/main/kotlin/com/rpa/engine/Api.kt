package com.rpa.engine

// ---------------------------------------------------------------------------------------------
// The automation library scripts see: Point, Region, Color, click(), wait(), OnScreenText, ...
// Names, argument orders and defaults follow Macrorify's EMScript reference.
// ---------------------------------------------------------------------------------------------

internal fun coord(d: Double): Int = Math.round(d).toInt()

class ColorValue(@JvmField val argb: Int) : HostObject {
    override fun typeName() = "Color"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "red" -> return Nums.box((argb shr 16) and 0xFF)
            "green" -> return Nums.box((argb shr 8) and 0xFF)
            "blue" -> return Nums.box(argb and 0xFF)
            "alpha" -> return Nums.box(argb ushr 24)
            "value" -> return Nums.box(argb.toDouble())
            "valueString", "toString", "hex" -> return toString()
            "isSame" -> {
                val other = Colors.parse(args.arg(0))
                val limit = args.numOr(1, 10.0)
                return Values.bool(Colors.deltaE(argb, other) <= limit)
            }
            "isExact" -> return Values.bool((Colors.parse(args.arg(0)) and 0xFFFFFF) == (argb and 0xFFFFFF))
        }
        throw ScriptError("Color has no method '$name'")
    }

    override fun equals(other: Any?) = other is ColorValue && other.argb == argb
    override fun hashCode() = argb
    override fun toString() = String.format("#%08X", argb)
}

internal object Colors {
    private val NAMES = hashMapOf(
        "black" to 0xFF000000.toInt(), "white" to 0xFFFFFFFF.toInt(), "red" to 0xFFFF0000.toInt(),
        "green" to 0xFF00FF00.toInt(), "blue" to 0xFF0000FF.toInt(), "yellow" to 0xFFFFFF00.toInt(),
        "cyan" to 0xFF00FFFF.toInt(), "magenta" to 0xFFFF00FF.toInt(), "gray" to 0xFF888888.toInt(),
        "grey" to 0xFF888888.toInt(), "orange" to 0xFFFFA500.toInt(), "transparent" to 0,
    )

    fun parse(v: Any?): Int = when (v) {
        is ColorValue -> v.argb
        is Double -> {
            val l = v.toLong()
            if (l in 0..0xFFFFFF) (0xFF000000L or l).toInt() else l.toInt()
        }
        is String -> parseString(v)
        else -> throw ScriptError("Expected a color but got ${Values.typeName(v)}")
    }

    private fun parseString(text: String): Int {
        val s = text.trim()
        NAMES[s.lowercase()]?.let { return it }
        val hex = if (s.startsWith("#")) s.substring(1) else if (s.startsWith("0x") || s.startsWith("0X")) s.substring(2) else s
        try {
            when (hex.length) {
                6 -> return (0xFF000000L or hex.toLong(16)).toInt()
                8 -> return hex.toLong(16).toInt()
                3 -> {
                    val r = Character.digit(hex[0], 16)
                    val g = Character.digit(hex[1], 16)
                    val b = Character.digit(hex[2], 16)
                    if (r >= 0 && g >= 0 && b >= 0) {
                        return (0xFF shl 24) or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17)
                    }
                }
            }
        } catch (_: NumberFormatException) {
        }
        throw ScriptError("\"$text\" is not a color; use \"#RRGGBB\" or \"#AARRGGBB\"")
    }

    private fun lin(c: Int): Double {
        val v = c / 255.0
        return if (v > 0.04045) Math.pow((v + 0.055) / 1.055, 2.4) else v / 12.92
    }

    private fun labF(t: Double): Double = if (t > 0.008856) Math.cbrt(t) else 7.787 * t + 16.0 / 116.0

    /** CIE76 colour difference; about 2.3 is a just-noticeable difference. */
    fun deltaE(c1: Int, c2: Int): Double {
        val l1 = DoubleArray(3)
        val l2 = DoubleArray(3)
        lab(c1, l1)
        lab(c2, l2)
        val dl = l1[0] - l2[0]
        val da = l1[1] - l2[1]
        val db = l1[2] - l2[2]
        return Math.sqrt(dl * dl + da * da + db * db)
    }

    private fun lab(c: Int, out: DoubleArray) {
        val r = lin((c shr 16) and 0xFF)
        val g = lin((c shr 8) and 0xFF)
        val b = lin(c and 0xFF)
        val fx = labF((r * 0.4124 + g * 0.3576 + b * 0.1805) / 0.95047)
        val fy = labF(r * 0.2126 + g * 0.7152 + b * 0.0722)
        val fz = labF((r * 0.0193 + g * 0.1192 + b * 0.9505) / 1.08883)
        out[0] = 116 * fy - 16
        out[1] = 500 * (fx - fy)
        out[2] = 200 * (fy - fz)
    }

    fun rgbDistance(c1: Int, c2: Int): Double {
        val dr = ((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)
        val dg = ((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)
        val db = (c1 and 0xFF) - (c2 and 0xFF)
        return Math.sqrt((dr * dr + dg * dg + db * db).toDouble())
    }
}

class PointValue(@JvmField val x: Double, @JvmField val y: Double) : HostObject {
    override fun typeName() = "Point"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "getX" -> return Nums.box(x)
            "getY" -> return Nums.box(y)
            "offset" -> return PointValue(x + args.numOr(0, 0.0), y + args.numOr(1, 0.0))
            "noScale" -> return this
            "click" -> {
                Api.click(rt, this, Api.cparam(args.arg(0)))
                return null
            }
            "getColor", "color" -> return Api.colorAt(rt, this)
            "toString" -> return toString()
        }
        throw ScriptError("Point has no method '$name'")
    }

    override fun getProp(rt: Interp, name: String): Any? = when (name) {
        "x" -> Nums.box(x)
        "y" -> Nums.box(y)
        else -> throw ScriptError("Point has no property '$name' (use getX() / getY())")
    }

    override fun equals(other: Any?) = other is PointValue && other.x == x && other.y == y
    override fun hashCode() = x.hashCode() * 31 + y.hashCode()
    override fun toString() = "Point(${Values.numStr(x)}, ${Values.numStr(y)})"
}

class RegionValue(
    @JvmField var x: Double,
    @JvmField var y: Double,
    @JvmField var w: Double,
    @JvmField var h: Double,
) : HostObject {
    override fun typeName() = "Region"

    fun middle() = PointValue(x + Math.floor(w / 2), y + Math.floor(h / 2))

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "getX" -> return Nums.box(x)
            "getY" -> return Nums.box(y)
            "getW", "getWidth" -> return Nums.box(w)
            "getH", "getHeight" -> return Nums.box(h)
            "setX" -> { x = args.num(0, "x"); return this }
            "setY" -> { y = args.num(0, "y"); return this }
            "setW" -> { w = args.num(0, "w"); return this }
            "setH" -> { h = args.num(0, "h"); return this }
            "getMiddlePoint", "getCenter", "middle" -> return middle()
            "offset" -> return RegionValue(x + args.numOr(0, 0.0), y + args.numOr(1, 0.0), w, h)
            "pad", "grow" -> {
                val p = args.numOr(0, 0.0)
                return RegionValue(x - p, y - p, w + 2 * p, h + 2 * p)
            }
            "shrink" -> {
                val p = args.numOr(0, 0.0)
                return RegionValue(x + p, y + p, Math.max(0.0, w - 2 * p), Math.max(0.0, h - 2 * p))
            }
            "noScale" -> return this
            "contains" -> {
                val p = Api.point(args.arg(0))
                return Values.bool(p.x >= x && p.x < x + w && p.y >= y && p.y < y + h)
            }
            "click" -> {
                val a0 = args.arg(0)
                if (a0 is String) throw ScriptError("Region.click(\"$a0\"): image templates are not supported by this console")
                Api.click(rt, middle(), Api.cparam(a0))
                return null
            }
            "getColors", "colors" -> return Api.colorsOf(rt, this)
            "readAsString", "readPlain" -> return Api.readString(rt, this, Api.tparam(args.arg(0)))
            "readAsNumber" -> {
                val text = Api.readString(rt, this, Api.tparam(args.arg(0)))
                return Api.parseNumber(text, args.arg(1))
            }
            "read" -> return Api.readMatches(rt, this, Api.tparam(args.arg(0)))
            "screenshot" -> return Api.screenshot(rt, coord(x), coord(y), coord(w), coord(h), args.arg(0))
            "highlight" -> {
                val color = if (args.arg(0) == null) 0xFFFF0000.toInt() else Colors.parse(args.arg(0))
                val width = args.intOr(1, 3)
                val opacity = args.numOr(2, 1.0).coerceIn(0.0, 1.0)
                val argb = ((opacity * 255).toInt() shl 24) or (color and 0xFFFFFF)
                rt.host.highlight(coord(x), coord(y), coord(w), coord(h), argb, width)
                return this
            }
            "find", "findAll", "findAny", "findMulti", "clickMulti", "exists", "waitFor" ->
                throw ScriptError("Region.$name(): image templates are not supported by this console")
            "clickText", "findText" ->
                throw ScriptError("Region.$name() is not supported yet; use read() and click the match")
            "toString" -> return toString()
        }
        throw ScriptError("Region has no method '$name'")
    }

    override fun getProp(rt: Interp, name: String): Any? = when (name) {
        "x" -> Nums.box(x)
        "y" -> Nums.box(y)
        "w", "width" -> Nums.box(w)
        "h", "height" -> Nums.box(h)
        else -> throw ScriptError("Region has no property '$name'")
    }

    override fun toString() =
        "Region(${Values.numStr(x)}, ${Values.numStr(y)}, ${Values.numStr(w)}, ${Values.numStr(h)})"
}

/** Click parameters: how many times, how long to press, and how long to wait afterwards. */
class CParamValue(
    @JvmField var repeat: Double = 1.0,
    @JvmField var hold: Double = 0.0,
    @JvmField var delay: Double = 0.0,
    @JvmField var waitNext: Double = 100.0,
    @JvmField var random: Double = 0.0,
) : HostObject {
    override fun typeName() = "CParam"

    fun copy() = CParamValue(repeat, hold, delay, waitNext, random)

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "repeat" -> repeat = args.num(0, "repeat")
            "hold" -> hold = args.num(0, "hold")
            "delay" -> delay = args.num(0, "delay")
            "waitNext" -> waitNext = args.num(0, "waitNext")
            "random" -> random = args.num(0, "random")
            "toString" -> return toString()
            else -> throw ScriptError("CParam has no method '$name'")
        }
        return this
    }

    override fun toString() = "CParam(repeat=${Values.numStr(repeat)}, hold=${Values.numStr(hold)}, " +
        "delay=${Values.numStr(delay)}, waitNext=${Values.numStr(waitNext)}, random=${Values.numStr(random)})"
}

/** Swipe parameters. `duration` is this console's addition; Macrorify estimates it from the path. */
class SParamValue(
    @JvmField var repeat: Double = 1.0,
    @JvmField var delay: Double = 0.0,
    @JvmField var waitNext: Double = 100.0,
    @JvmField var random: Double = 0.0,
    @JvmField var duration: Double = -1.0,
) : HostObject {
    override fun typeName() = "SParam"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "repeat" -> repeat = args.num(0, "repeat")
            "delay" -> delay = args.num(0, "delay")
            "waitNext" -> waitNext = args.num(0, "waitNext")
            "random" -> random = args.num(0, "random")
            "duration" -> duration = args.num(0, "duration")
            else -> throw ScriptError("SParam has no method '$name'")
        }
        return this
    }
}

/** Text-recognition parameters. */
class TParamValue(
    @JvmField var timeout: Double = 0.0,
    @JvmField var sRate: Double = 0.0,
    @JvmField var mScore: Double = 0.8,
    @JvmField var scale: Double = 1.0,
    /** 0 = word, 1 = line, 2 = paragraph */
    @JvmField var segMode: Double = 1.0,
    @JvmField var whitelist: String = "",
    @JvmField var blacklist: String = "",
    @JvmField var caseSensitive: Boolean = false,
) : HostObject {
    override fun typeName() = "TParam"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "whitelist" -> whitelist = args.str(0)
            "blacklist" -> blacklist = args.str(0)
            "timeout" -> timeout = args.num(0, "timeout")
            "sRate" -> sRate = args.num(0, "sRate")
            "mScore" -> mScore = args.num(0, "mScore")
            "scale" -> scale = args.num(0, "scale")
            "segMode", "segmentMode" -> segMode = args.num(0, "segMode")
            "caseSensitive" -> caseSensitive = args.boolOr(0, true)
            else -> throw ScriptError("TParam has no method '$name'")
        }
        return this
    }

    fun filter(text: String): String {
        if (whitelist.isEmpty() && blacklist.isEmpty()) return text
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (whitelist.isNotEmpty() && whitelist.indexOf(ch) < 0) continue
            if (blacklist.isNotEmpty() && blacklist.indexOf(ch) >= 0) continue
            sb.append(ch)
        }
        return sb.toString()
    }
}

/** One piece of recognised text and where it is on screen. */
class MatchTextValue(@JvmField val text: String, @JvmField val region: RegionValue) : HostObject {
    override fun typeName() = "MatchText"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "getText", "text", "toString" -> return text
            "getRegion", "region" -> return region
            "getMiddlePoint", "getPoint" -> return region.middle()
            "getX" -> return Nums.box(region.x)
            "getY" -> return Nums.box(region.y)
            "getW" -> return Nums.box(region.w)
            "getH" -> return Nums.box(region.h)
            "click" -> {
                Api.click(rt, region.middle(), Api.cparam(args.arg(0)))
                return null
            }
        }
        throw ScriptError("MatchText has no method '$name'")
    }

    override fun getProp(rt: Interp, name: String): Any? = when (name) {
        "text" -> text
        "region" -> region
        else -> throw ScriptError("MatchText has no property '$name'")
    }

    override fun toString() = text
}

class OnScreenTextValue(
    private var x: Double,
    private var y: Double,
    private var w: Double,
    private var h: Double,
    private var fullscreen: Boolean,
) : HostObject {
    private var text = ""
    private var textSize = 14.0
    private var textColor = 0xFFFFFFFF.toInt()
    private var background = 0xB0000000.toInt()
    private var clickable = false
    private var hidden = false
    private var overlay: Overlay? = null

    override fun typeName() = "OnScreenText"

    private fun spec() = OverlaySpec(
        coord(x), coord(y), if (w < 0) -1 else coord(w), if (h < 0) -1 else coord(h),
        text, textSize.toFloat(), textColor, background, clickable, hidden, fullscreen,
    )

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "setText" -> text = args.str(0)
            "setTextSize" -> textSize = args.num(0, "text size")
            "setTextColor" -> textColor = Colors.parse(args.arg(0))
            "setBackgroundColor", "setBackground" -> background = Colors.parse(args.arg(0))
            "clickable", "setClickable" -> clickable = args.boolOr(0, true)
            "setPosition", "move" -> {
                val a0 = args.arg(0)
                if (a0 is PointValue) {
                    x = a0.x
                    y = a0.y
                } else {
                    x = args.num(0, "x")
                    y = args.num(1, "y")
                }
            }
            "setX" -> x = args.num(0, "x")
            "setY" -> y = args.num(0, "y")
            "setSize" -> {
                w = args.num(0, "width")
                h = args.num(1, "height")
            }
            "setRegion" -> {
                val r = args.arg(0) as? RegionValue ?: throw ScriptError("setRegion needs a Region")
                x = r.x; y = r.y; w = r.w; h = r.h
            }
            "show" -> {
                var o = overlay
                if (o == null) {
                    o = rt.host.newOverlay()
                    overlay = o
                    rt.track(o)
                }
                o.apply(spec())
            }
            "hidden", "setHidden", "hide" -> {
                hidden = args.boolOr(0, true)
                overlay?.apply(spec())
            }
            "off", "remove", "dismiss" -> {
                val o = overlay
                if (o != null) {
                    overlay = null
                    rt.untrack(o)
                    o.remove()
                }
            }
            "getClickState" -> {
                val o = overlay ?: return Nums.box(0)
                return Nums.box(if (clickable && o.takeClick()) 1 else 0)
            }
            "getText" -> return text
            "isShowing" -> return Values.bool(overlay != null)
            else -> throw ScriptError("OnScreenText has no method '$name'")
        }
        return this
    }
}

class StopwatchValue(start: Boolean) : HostObject {
    private var running = false
    private var startedAt = 0L
    private var accumulated = 0L

    init {
        if (start) start()
    }

    private fun start() {
        if (!running) {
            running = true
            startedAt = System.nanoTime()
        }
    }

    private fun elapsed(): Double {
        var ns = accumulated
        if (running) ns += System.nanoTime() - startedAt
        return (ns / 1_000_000).toDouble()
    }

    override fun typeName() = "Stopwatch"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "start" -> start()
            "stop" -> if (running) {
                accumulated += System.nanoTime() - startedAt
                running = false
            }
            "reset" -> {
                accumulated = 0
                running = false
            }
            "restart" -> {
                accumulated = 0
                running = true
                startedAt = System.nanoTime()
            }
            "elapsed" -> return Nums.box(elapsed())
            "isRunning" -> return Values.bool(running)
            "isElapsed" -> return Values.bool(elapsed() >= args.num(0, "time"))
            else -> throw ScriptError("Stopwatch has no method '$name'")
        }
        return this
    }
}

internal object Api {
    /** Macrorify features that need files or screens this console does not have. */
    val UNSUPPORTED: Set<String> = hashSetOf(
        "Template", "TemplateBuilder", "FParam", "MParam", "Match", "Setting", "File",
        "Recorder", "TextView", "EditText", "Overlay", "DateTime", "TimeSpan", "MultiSwipeBuilder",
        "Var", "Dialog", "Http", "Json",
    )

    private val TABLE: Map<String, Any?> by lazy { build() }

    fun builtins(): Map<String, Any?> = TABLE

    // ----- conversions --------------------------------------------------------------------------

    fun point(v: Any?): PointValue = when (v) {
        is PointValue -> v
        is RegionValue -> v.middle()
        is MatchTextValue -> v.region.middle()
        is ScriptArray -> if (v.size >= 2 && v.data[0] is Double && v.data[1] is Double) {
            PointValue(v.data[0] as Double, v.data[1] as Double)
        } else throw ScriptError("Expected a Point but got an array")
        else -> throw ScriptError("Expected a Point but got ${Values.typeName(v)}")
    }

    fun cparam(v: Any?): CParamValue = when (v) {
        null -> CParamValue()
        is CParamValue -> v
        is Double -> CParamValue(repeat = v)
        else -> throw ScriptError("Expected a CParam or a repeat count but got ${Values.typeName(v)}")
    }

    fun tparam(v: Any?): TParamValue = when (v) {
        null -> TParamValue()
        is TParamValue -> v
        is String -> TParamValue(whitelist = v)
        else -> throw ScriptError("Expected a TParam or a whitelist string but got ${Values.typeName(v)}")
    }

    private fun sparam(v: Any?): SParamValue = when (v) {
        null -> SParamValue()
        is SParamValue -> v
        is Double -> SParamValue(repeat = v)
        else -> throw ScriptError("Expected an SParam or a repeat count but got ${Values.typeName(v)}")
    }

    // ----- actions ------------------------------------------------------------------------------

    fun click(rt: Interp, p: PointValue, cp: CParamValue) {
        val n = Math.max(1, cp.repeat.toInt())
        val hold = Math.max(1L, cp.hold.toLong())
        for (i in 0 until n) {
            rt.checkStop()
            var x = p.x
            var y = p.y
            if (cp.random > 0) {
                x += (rt.random.nextDouble() * 2 - 1) * cp.random
                y += (rt.random.nextDouble() * 2 - 1) * cp.random
            }
            rt.host.tap(coord(x), coord(y), hold)
            if (i < n - 1 && cp.delay > 0) rt.host.sleep(cp.delay.toLong())
        }
        if (cp.waitNext > 0) rt.host.sleep(cp.waitNext.toLong())
    }

    private fun swipe(rt: Interp, pts: List<PointValue>, sp: SParamValue) {
        if (pts.size < 2) throw ScriptError("swipe needs at least two points")
        val n = Math.max(1, sp.repeat.toInt())
        val xs = IntArray(pts.size)
        val ys = IntArray(pts.size)
        for (r in 0 until n) {
            rt.checkStop()
            var length = 0.0
            for (i in pts.indices) {
                var x = pts[i].x
                var y = pts[i].y
                if (sp.random > 0) {
                    x += (rt.random.nextDouble() * 2 - 1) * sp.random
                    y += (rt.random.nextDouble() * 2 - 1) * sp.random
                }
                xs[i] = coord(x)
                ys[i] = coord(y)
                if (i > 0) length += Math.hypot((xs[i] - xs[i - 1]).toDouble(), (ys[i] - ys[i - 1]).toDouble())
            }
            // Without an explicit duration, move at roughly two pixels per millisecond.
            val duration = if (sp.duration > 0) sp.duration.toLong() else (length / 2).toLong().coerceIn(150, 3000)
            rt.host.swipe(xs, ys, pts.size, duration)
            if (r < n - 1 && sp.delay > 0) rt.host.sleep(sp.delay.toLong())
        }
        if (sp.waitNext > 0) rt.host.sleep(sp.waitNext.toLong())
    }

    // ----- screen -------------------------------------------------------------------------------

    private fun ensure(rt: Interp, n: Int) {
        if (rt.bufX.size < n) {
            val cap = Math.max(n, 256)
            rt.bufX = IntArray(cap)
            rt.bufY = IntArray(cap)
            rt.bufC = IntArray(cap)
        }
    }

    fun colorAt(rt: Interp, p: PointValue): Any? {
        ensure(rt, 1)
        rt.bufX[0] = coord(p.x)
        rt.bufY[0] = coord(p.y)
        if (!rt.host.readPixels(rt.bufX, rt.bufY, 1, rt.bufC)) return null
        val c = rt.bufC[0]
        return if (c == 0) null else ColorValue(c)
    }

    private fun colorsAt(rt: Interp, pts: ScriptArray): Any? {
        val n = pts.size
        ensure(rt, n)
        val xs = rt.bufX
        val ys = rt.bufY
        val data = pts.data
        for (i in 0 until n) {
            val p = data[i]
            val pv = if (p is PointValue) p else point(p)
            xs[i] = coord(pv.x)
            ys[i] = coord(pv.y)
        }
        val cs = rt.bufC
        if (!rt.host.readPixels(xs, ys, n, cs)) return null
        val out = arrayOfNulls<Any?>(if (n < 4) 4 else n)
        for (i in 0 until n) {
            val c = cs[i]
            if (c != 0) out[i] = ColorValue(c)
        }
        return ScriptArray(out, n)
    }

    fun colorsOf(rt: Interp, r: RegionValue): Any? {
        val w = coord(r.w)
        val h = coord(r.h)
        if (w <= 0 || h <= 0) return ScriptArray()
        if (w.toLong() * h > 4_000_000) throw ScriptError("Region is too large to read every pixel ($w x $h)")
        val buf = IntArray(w * h)
        if (!rt.host.readRect(coord(r.x), coord(r.y), w, h, buf)) return null
        val out = arrayOfNulls<Any?>(if (buf.size < 4) 4 else buf.size)
        for (i in buf.indices) {
            val c = buf[i]
            if (c != 0) out[i] = ColorValue(c)
        }
        return ScriptArray(out, buf.size)
    }

    // ----- text recognition -----------------------------------------------------------------------

    private fun ocr(rt: Interp, r: RegionValue, tp: TParamValue): List<OcrBlock>? {
        var x = coord(r.x)
        var y = coord(r.y)
        var w = coord(r.w)
        var h = coord(r.h)
        if (w <= 0 || h <= 0) {
            // An empty region means the whole screen.
            x = 0
            y = 0
            w = rt.host.screenWidth()
            h = rt.host.screenHeight()
        }
        return rt.host.recognizeText(x, y, w, h, if (tp.scale > 0) tp.scale else 1.0)
    }

    /** All text in the region, filtered; null when nothing could be read at all. */
    fun readString(rt: Interp, r: RegionValue, tp: TParamValue): Any? {
        val blocks = ocr(rt, r, tp) ?: return null
        if (blocks.isEmpty()) return null
        val sb = StringBuilder()
        for (b in blocks) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(b.text)
        }
        return tp.filter(sb.toString())
    }

    fun readMatches(rt: Interp, r: RegionValue, tp: TParamValue): Any? {
        val out = ScriptArray()
        val blocks = ocr(rt, r, tp) ?: return out
        val mode = tp.segMode.toInt()
        for (b in blocks) {
            if (mode >= 2) {
                add(out, tp, b.text, b.x, b.y, b.w, b.h)
                continue
            }
            for (l in b.lines) {
                if (mode == 1 || l.words.isEmpty()) {
                    add(out, tp, l.text, l.x, l.y, l.w, l.h)
                } else {
                    for (wd in l.words) add(out, tp, wd.text, wd.x, wd.y, wd.w, wd.h)
                }
            }
        }
        return out
    }

    private fun add(out: ScriptArray, tp: TParamValue, text: String, x: Int, y: Int, w: Int, h: Int) {
        val t = tp.filter(text)
        if (t.isEmpty()) return
        out.push(MatchTextValue(t, RegionValue(x.toDouble(), y.toDouble(), w.toDouble(), h.toDouble())))
    }

    /** `Num.parse`: a number stays itself, text is parsed, anything else gives [default]. */
    fun parseNumber(v: Any?, default: Any?): Any? {
        if (v is Double) return v
        if (v is String) {
            val d = v.trim().toDoubleOrNull()
            if (d != null && !d.isNaN()) return Nums.box(d)
        }
        return default
    }

    /** Saves part of the screen as a picture named [name] (null or "" = by the time); returns where. */
    fun screenshot(rt: Interp, x: Int, y: Int, w: Int, h: Int, name: Any?): String? {
        if (w <= 0 || h <= 0) throw ScriptError("screenshot: the region is empty (${w}x$h)")
        val n = if (name == null) null else Values.str(name).trim().ifEmpty { null }
        return rt.host.saveScreenshot(x, y, w, h, n)
    }

    // ----- the table of global names --------------------------------------------------------------

    private fun fn(m: HashMap<String, Any?>, name: String, f: (Interp, Array<Any?>) -> Any?) {
        m[name] = NativeFn(name, f)
    }

    private fun build(): Map<String, Any?> {
        val m = HashMap<String, Any?>()

        fn(m, "wait") { rt, a ->
            val ms = a.numOr(0, 0.0).toLong()
            if (ms > 0) rt.host.sleep(ms) else rt.checkStop()
            null
        }
        m["sleep"] = m["wait"]

        fn(m, "click") { rt, a ->
            val a0 = a.arg(0)
            if (a0 is Double && a.arg(1) is Double) {
                // click(x, y [, param])
                click(rt, PointValue(a0, a[1] as Double), cparam(a.arg(2)))
            } else {
                click(rt, point(a0), cparam(a.arg(1)))
            }
            null
        }

        fn(m, "swipe") { rt, a ->
            val a0 = a.arg(0)
            if (a0 is ScriptArray) {
                val pts = ArrayList<PointValue>(a0.size)
                for (i in 0 until a0.size) pts.add(point(a0.data[i]))
                val sp = sparam(a.arg(1))
                if (a.arg(2) is Double) sp.duration = a[2] as Double
                swipe(rt, pts, sp)
            } else {
                // swipe(from, to [, duration | SParam])
                val pts = listOf(point(a0), point(a.arg(1)))
                val third = a.arg(2)
                val sp = if (third is Double) SParamValue(duration = third) else sparam(third)
                swipe(rt, pts, sp)
            }
            null
        }

        fn(m, "print") { rt, a ->
            val sb = StringBuilder()
            for (i in a.indices) {
                if (i > 0) sb.append(' ')
                sb.append(Values.str(a[i]))
            }
            rt.host.log(sb.toString())
            null
        }
        m["println"] = m["print"]
        m["log"] = m["print"]

        fn(m, "toast") { rt, a ->
            rt.host.toast(a.str(0))
            null
        }
        fn(m, "vibrate") { rt, a ->
            rt.host.vibrate(a.numOr(0, 100.0).toLong())
            null
        }
        fn(m, "str") { _, a -> a.str(0) }
        fn(m, "num") { _, a -> parseNumber(a.arg(0), a.arg(1)) }
        fn(m, "typeof") { _, a -> Values.typeName(a.arg(0)) }

        m["Point"] = NativeClass("Point") { _, a ->
            val a0 = a.arg(0)
            if (a0 is PointValue) PointValue(a0.x, a0.y) else PointValue(a.numOr(0, 0.0), a.numOr(1, 0.0))
        }.method("scale") { _, a -> point(a.arg(0)) }

        m["Region"] = NativeClass("Region") { _, a ->
            val a0 = a.arg(0)
            if (a0 is RegionValue) RegionValue(a0.x, a0.y, a0.w, a0.h)
            else RegionValue(a.numOr(0, 0.0), a.numOr(1, 0.0), a.numOr(2, 0.0), a.numOr(3, 0.0))
        }.method("deviceReg") { rt, _ ->
            RegionValue(0.0, 0.0, rt.host.screenWidth().toDouble(), rt.host.screenHeight().toDouble())
        }.method("scale") { _, a -> a.arg(0) }
            .method("highlightOff") { rt, _ ->
                rt.host.highlightOff()
                null
            }

        m["Color"] = NativeClass("Color") { _, a -> ColorValue(Colors.parse(a.arg(0))) }
            .method("get") { rt, a ->
                val a0 = a.arg(0)
                if (a0 is Double && a.arg(1) is Double) colorAt(rt, PointValue(a0, a[1] as Double)) else colorAt(rt, point(a0))
            }
            .method("getAll") { rt, a ->
                when (val src = a.arg(0)) {
                    is ScriptArray -> colorsAt(rt, src)
                    is RegionValue -> colorsOf(rt, src)
                    else -> throw ScriptError("Color.getAll needs an array of Points or a Region, got ${Values.typeName(src)}")
                }
            }
            .method("deltaE") { _, a -> Nums.box(Colors.deltaE(Colors.parse(a.arg(0)), Colors.parse(a.arg(1)))) }
            .method("compare") { _, a -> Nums.box(Colors.deltaE(Colors.parse(a.arg(0)), Colors.parse(a.arg(1)))) }
            .method("compareRGB") { _, a -> Nums.box(Colors.rgbDistance(Colors.parse(a.arg(0)), Colors.parse(a.arg(1)))) }
            .method("rgb") { _, a ->
                ColorValue((0xFF shl 24) or (a.int(0, "red").coerceIn(0, 255) shl 16) or
                    (a.int(1, "green").coerceIn(0, 255) shl 8) or a.int(2, "blue").coerceIn(0, 255))
            }

        m["CParam"] = NativeClass("CParam") { _, a ->
            val a0 = a.arg(0)
            if (a0 is CParamValue) a0.copy()
            else CParamValue(a.numOr(0, 1.0), a.numOr(1, 0.0), a.numOr(2, 0.0), a.numOr(3, 100.0), a.numOr(4, 0.0))
        }.method("repeat") { _, a -> CParamValue(repeat = a.num(0, "repeat")) }
            .method("hold") { _, a -> CParamValue(hold = a.num(0, "hold")) }
            .method("delay") { _, a -> CParamValue(delay = a.num(0, "delay")) }
            .method("waitNext") { _, a -> CParamValue(waitNext = a.num(0, "waitNext")) }
            .method("random") { _, a -> CParamValue(random = a.num(0, "random")) }

        m["SParam"] = NativeClass("SParam") { _, a ->
            val a0 = a.arg(0)
            if (a0 is SParamValue) SParamValue(a0.repeat, a0.delay, a0.waitNext, a0.random, a0.duration)
            else SParamValue(a.numOr(0, 1.0), a.numOr(1, 0.0), a.numOr(2, 100.0), a.numOr(3, 0.0))
        }.method("repeat") { _, a -> SParamValue(repeat = a.num(0, "repeat")) }
            .method("delay") { _, a -> SParamValue(delay = a.num(0, "delay")) }
            .method("waitNext") { _, a -> SParamValue(waitNext = a.num(0, "waitNext")) }
            .method("random") { _, a -> SParamValue(random = a.num(0, "random")) }
            .method("duration") { _, a -> SParamValue(duration = a.num(0, "duration")) }

        m["TParam"] = NativeClass("TParam") { _, a ->
            val a0 = a.arg(0)
            if (a0 is TParamValue) {
                TParamValue(a0.timeout, a0.sRate, a0.mScore, a0.scale, a0.segMode, a0.whitelist, a0.blacklist, a0.caseSensitive)
            } else {
                TParamValue(
                    a.numOr(0, 0.0), a.numOr(1, 0.0), a.numOr(2, 0.8), a.numOr(3, 1.0), a.numOr(4, 1.0),
                    if (a.arg(5) == null) "" else a.str(5), if (a.arg(6) == null) "" else a.str(6), a.boolOr(7, false),
                )
            }
        }.method("whitelist") { _, a -> TParamValue(whitelist = a.str(0)) }
            .method("blacklist") { _, a -> TParamValue(blacklist = a.str(0)) }
            .method("scale") { _, a -> TParamValue(scale = a.num(0, "scale")) }
            .method("segMode") { _, a -> TParamValue(segMode = a.num(0, "segMode")) }
            .method("timeout") { _, a -> TParamValue(timeout = a.num(0, "timeout")) }

        m["OnScreenText"] = NativeClass("OnScreenText") { _, a ->
            val a0 = a.arg(0)
            if (a0 is RegionValue) OnScreenTextValue(a0.x, a0.y, a0.w, a0.h, a.boolOr(1, false))
            else OnScreenTextValue(a.numOr(0, 0.0), a.numOr(1, 0.0), a.numOr(2, -1.0), a.numOr(3, -1.0), a.boolOr(4, false))
        }

        m["Cache"] = NativeClass("Cache", null)
            .method("screen") { rt, _ ->
                rt.host.setScreenCache(true)
                null
            }
            .method("screenOff") { rt, _ ->
                rt.host.setScreenCache(false)
                null
            }
            .method("screenRefresh") { rt, _ ->
                rt.host.setScreenCache(false)
                rt.host.setScreenCache(true)
                null
            }
            .method("region") { _, _ -> null }
            .method("regionOff") { _, _ -> null }
            .method("regionRefresh") { _, _ -> null }
            .method("clearImage") { _, _ -> null }
            .method("loadVars") { _, _ -> null }

        m["Sys"] = NativeClass("Sys", null)
            .method("toast") { rt, a ->
                rt.host.toast(a.str(0))
                null
            }
            .method("alert") { rt, a ->
                rt.host.log(a.str(0))
                rt.host.toast(a.str(0))
                null
            }
            .method("err") { _, a -> throw ScriptError(a.str(0)) }
            .method("noti") { rt, _ ->
                rt.host.beep()
                null
            }
            .method("vibrate") { rt, a ->
                rt.host.vibrate(a.numOr(0, 100.0).toLong())
                null
            }
            .method("stop") { _, _ -> throw StopSignal() }
            .method("currentTime") { _, _ -> System.currentTimeMillis().toDouble() }
            .method("elapsedTime") { rt, _ -> Nums.box(rt.elapsedMs().toDouble()) }
            .method("wait") { rt, a ->
                rt.host.sleep(a.numOr(0, 0.0).toLong())
                null
            }

        m["Env"] = NativeClass("Env", null)
            .method("deviceW") { rt, _ -> Nums.box(rt.host.screenWidth()) }
            .method("deviceH") { rt, _ -> Nums.box(rt.host.screenHeight()) }
            .method("macroW") { rt, _ -> Nums.box(rt.host.screenWidth()) }
            .method("macroH") { rt, _ -> Nums.box(rt.host.screenHeight()) }
            .method("macroX") { _, a -> a.arg(0) }
            .method("macroY") { _, a -> a.arg(0) }
            .method("deviceX") { _, a -> a.arg(0) }
            .method("deviceY") { _, a -> a.arg(0) }
            .method("isLandscape") { rt, _ -> Values.bool(rt.host.screenWidth() > rt.host.screenHeight()) }
            .method("setMessageStop") { rt, a ->
                rt.stopMessage = a.str(0)
                null
            }

        m["Num"] = NativeClass("Num", null)
            .method("parse") { _, a -> parseNumber(a.arg(0), a.arg(1)) }
            .method("isNumber") { _, a -> Values.bool(a.arg(0) is Double) }
            .method("toInt") { _, a -> Nums.box(Math.floor(a.num(0, "value"))) }

        m["Str"] = NativeClass("Str") { _, a -> a.str(0) }
            .method("join") { _, a ->
                // Accept join(separator, array) and join(array, separator).
                val arr = (a.arg(0) as? ScriptArray) ?: (a.arg(1) as? ScriptArray)
                    ?: throw ScriptError("Str.join needs an array")
                val sep = if (a.arg(0) is ScriptArray) (if (a.arg(1) == null) "" else a.str(1)) else a.str(0)
                val sb = StringBuilder()
                for (i in 0 until arr.size) {
                    if (i > 0) sb.append(sep)
                    sb.append(Values.str(arr.data[i]))
                }
                sb.toString()
            }
            .method("format") { _, a -> Strings.format(a.str(0), a, 1) }
            .method("lockMatch") { _, a -> Nums.box(Strings.lockMatch(a.str(0), a.str(1))) }
            .method("valueOf") { _, a -> a.str(0) }
            .method("fromCharCode") { _, a -> Strings.charStr(a.int(0, "code").toChar()) }

        m["Math"] = mathClass()

        m["Stopwatch"] = NativeClass("Stopwatch") { _, a -> StopwatchValue(a.boolOr(0, false)) }
        m["Map"] = NativeClass("Map") { _, _ -> ScriptMap() }
        m["Array"] = NativeClass("Array") { _, a ->
            // Array(n, fill) → n copies of fill; Array() → empty
            val out = ScriptArray()
            val n = a.intOr(0, 0)
            if (n > 50_000_000) throw ScriptError("Array($n): too large")
            for (i in 0 until n) out.push(a.arg(1))
            out
        }

        val con = NativeClass("Con", null)
        for (name in arrayOf("log", "print", "println", "info", "warn", "error", "debug")) {
            con.method(name) { rt, a ->
                val sb = StringBuilder()
                for (i in a.indices) {
                    if (i > 0) sb.append(' ')
                    sb.append(Values.str(a[i]))
                }
                rt.host.log(sb.toString())
                null
            }
        }
        con.method("clear") { _, _ -> null }
        m["Con"] = con
        m["console"] = con
        m["Console"] = con

        // screenshot([name]): saves the whole screen as a picture; Region(...).screenshot([name]) a part.
        fn(m, "screenshot") { rt, a -> screenshot(rt, 0, 0, rt.host.screenWidth(), rt.host.screenHeight(), a.arg(0)) }

        // Macrorify's ScreenCapture: here the screen is only captured while a script reads it, so
        // stop() has nothing to do. screenshot() is this console's own addition.
        m["ScreenCapture"] = NativeClass("ScreenCapture", null)
            .method("stop") { _, _ -> true }
            .method("isRunning") { _, _ -> true }
            .method("screenshot") { rt, a -> screenshot(rt, 0, 0, rt.host.screenWidth(), rt.host.screenHeight(), a.arg(0)) }

        m["Clipboard"] = NativeClass("Clipboard", null)
            .method("get") { rt, _ -> rt.host.clipboardGet() }
            .method("getText") { rt, _ -> rt.host.clipboardGet() }
            .method("set") { rt, a ->
                rt.host.clipboardSet(a.str(0))
                null
            }
            .method("setText") { rt, a ->
                rt.host.clipboardSet(a.str(0))
                null
            }

        m["Touch"] = touchClass()
        return m
    }

    private fun mathClass(): NativeClass {
        val c = NativeClass("Math", null)
        fun one(name: String, f: (Double) -> Double) {
            c.method(name) { _, a -> Nums.box(f(a.num(0, "Math.$name argument"))) }
        }
        one("abs") { Math.abs(it) }
        one("floor") { Math.floor(it) }
        one("ceil") { Math.ceil(it) }
        one("round") { Math.floor(it + 0.5) }
        one("rint") { Math.rint(it) }
        one("trunc") { if (it < 0) Math.ceil(it) else Math.floor(it) }
        one("sqrt") { Math.sqrt(it) }
        one("cbrt") { Math.cbrt(it) }
        one("sin") { Math.sin(it) }
        one("cos") { Math.cos(it) }
        one("tan") { Math.tan(it) }
        one("asin") { Math.asin(it) }
        one("acos") { Math.acos(it) }
        one("atan") { Math.atan(it) }
        one("exp") { Math.exp(it) }
        one("log") { Math.log(it) }
        one("log10") { Math.log10(it) }
        one("signum") { Math.signum(it) }
        one("sign") { Math.signum(it) }
        one("toRadians") { Math.toRadians(it) }
        one("toDegrees") { Math.toDegrees(it) }
        c.method("pow") { _, a -> Nums.box(Math.pow(a.num(0, "base"), a.num(1, "exponent"))) }
        c.method("atan2") { _, a -> Nums.box(Math.atan2(a.num(0, "y"), a.num(1, "x"))) }
        c.method("hypot") { _, a -> Nums.box(Math.hypot(a.num(0, "x"), a.num(1, "y"))) }
        c.method("min") { _, a ->
            var r = a.num(0, "Math.min argument")
            for (i in 1 until a.size) r = Math.min(r, a.num(i, "Math.min argument"))
            Nums.box(r)
        }
        c.method("max") { _, a ->
            var r = a.num(0, "Math.max argument")
            for (i in 1 until a.size) r = Math.max(r, a.num(i, "Math.max argument"))
            Nums.box(r)
        }
        c.method("random") { rt, _ -> rt.random.nextDouble() }
        c.method("randomRange") { rt, a ->
            // Whole number between the two bounds, both included.
            val lo = Math.ceil(Math.min(a.num(0, "min"), a.num(1, "max")))
            val hi = Math.floor(Math.max(a.num(0, "min"), a.num(1, "max")))
            if (hi < lo) Nums.box(lo) else Nums.box(lo + Math.floor(rt.random.nextDouble() * (hi - lo + 1)))
        }
        c.const("PI", Math.PI)
        c.const("E", Math.E)
        return c
    }

    /**
     * Low-level touch. The gesture is collected between down() and up() and sent as one stroke on
     * up(), taking as long as the script spent between the two calls.
     */
    private fun touchClass(): NativeClass {
        class State {
            val xs = ArrayList<Int>()
            val ys = ArrayList<Int>()
            var startedAt = 0L
        }

        val states = java.util.WeakHashMap<Interp, State>()
        fun state(rt: Interp): State = synchronized(states) { states.getOrPut(rt) { State() } }
        fun xy(a: Array<Any?>): PointValue {
            val a0 = a.arg(0)
            return if (a0 is Double && a.arg(1) is Double) PointValue(a0, a[1] as Double) else point(a0)
        }

        val c = NativeClass("Touch", null)
        c.method("down") { rt, a ->
            val s = state(rt)
            val p = xy(a)
            s.xs.clear()
            s.ys.clear()
            s.xs.add(coord(p.x))
            s.ys.add(coord(p.y))
            s.startedAt = System.nanoTime()
            null
        }
        c.method("move") { rt, a ->
            val s = state(rt)
            if (s.xs.isEmpty()) throw ScriptError("Touch.move() called before Touch.down()")
            val p = xy(a)
            s.xs.add(coord(p.x))
            s.ys.add(coord(p.y))
            null
        }
        c.method("up") { rt, _ ->
            val s = state(rt)
            if (s.xs.isEmpty()) throw ScriptError("Touch.up() called before Touch.down()")
            val ms = ((System.nanoTime() - s.startedAt) / 1_000_000).coerceIn(1, 60_000)
            if (s.xs.size == 1) {
                rt.host.tap(s.xs[0], s.ys[0], ms)
            } else {
                rt.host.swipe(s.xs.toIntArray(), s.ys.toIntArray(), s.xs.size, Math.max(ms, 50))
            }
            s.xs.clear()
            s.ys.clear()
            null
        }
        c.method("dispatch") { _, _ -> null }
        return c
    }
}
