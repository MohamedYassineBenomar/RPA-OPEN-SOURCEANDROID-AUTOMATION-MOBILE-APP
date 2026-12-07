package com.rpa.engine

/**
 * A synthetic screen built from layered shapes. The same definition is rendered by [pixel] here and
 * by the JavaScript reference implementation in [JsReference], so both see identical pixels.
 *
 * Each layer is `[x, y, w, h, argb, noise, flicker, period, phase, shape]`:
 * noise jitters every channel by ±noise, flicker makes that jitter change per frame, a non-zero
 * period shows the layer only on alternating runs of `period` frames, and shape 1 is an ellipse.
 */
class Scene(val layers: List<IntArray>, val background: Int, val backgroundNoise: Int) {
    fun pixel(x: Int, y: Int, frame: Int): Int {
        if (x < 0 || y < 0 || x >= W || y >= H) return 0
        for (l in layers) {
            val lx = l[0]
            val ly = l[1]
            val lw = l[2]
            val lh = l[3]
            if (x < lx || y < ly || x >= lx + lw || y >= ly + lh) continue
            val period = l[7]
            if (period > 0 && (frame / period) % 2 != l[8]) continue
            if (l[9] == 1) {
                val dx = (2 * (x - lx) + 1 - lw).toLong()
                val dy = (2 * (y - ly) + 1 - lh).toLong()
                if (dx * dx * lh * lh + dy * dy * lw * lw > lw.toLong() * lw * lh * lh) continue
            }
            return shade(l[4], l[5], if (l[6] != 0) frame else 0, x, y)
        }
        return shade(background, backgroundNoise, frame, x, y)
    }

    private fun shade(argb: Int, noise: Int, f: Int, x: Int, y: Int): Int {
        if (noise == 0) return argb or (0xFF shl 24)
        var h = (x * 73856093) xor (y * 19349663) xor (f * 83492791)
        h = h xor (h ushr 13)
        h *= 0x5bd1e995
        h = h xor (h ushr 15)
        val span = 2 * noise + 1
        val r = clamp(((argb shr 16) and 0xFF) + (h and 0xFF) % span - noise)
        val g = clamp(((argb shr 8) and 0xFF) + ((h ushr 8) and 0xFF) % span - noise)
        val b = clamp((argb and 0xFF) + ((h ushr 16) and 0xFF) % span - noise)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    /** The scene as a JavaScript array literal. */
    fun toJs(): String = layers.joinToString(",", "[", "]") { it.joinToString(",", "[", "]") }

    companion object {
        const val W = 1080
        const val H = 2400

        fun layer(
            x: Int, y: Int, w: Int, h: Int, rgb: Int,
            noise: Int = 0, flicker: Boolean = false, period: Int = 0, phase: Int = 0, ellipse: Boolean = false,
        ) = intArrayOf(x, y, w, h, rgb, noise, if (flicker) 1 else 0, period, phase, if (ellipse) 1 else 0)
    }
}

/** A [ScriptHost] that renders a [Scene], records everything the script does, and stops after a set number of sleeps. */
class FakeHost(
    private val scene: Scene?,
    private val maxSleeps: Int = Int.MAX_VALUE,
    /** 1-based indices of `getClickState()` calls that report a click. */
    private val clickAt: Set<Int> = emptySet(),
) : ScriptHost {
    val trace = ArrayList<String>()
    val logs = ArrayList<String>()
    var frame = 0
    private var sleeps = 0
    private var ocrCalls = 0
    private var clickCalls = 0
    var pixelReads = 0L

    override fun screenWidth() = Scene.W
    override fun screenHeight() = Scene.H

    override fun readPixels(xs: IntArray, ys: IntArray, count: Int, out: IntArray): Boolean {
        val s = scene ?: return false
        for (i in 0 until count) out[i] = s.pixel(xs[i], ys[i], frame)
        pixelReads += count
        return true
    }

    override fun readRect(x: Int, y: Int, w: Int, h: Int, out: IntArray): Boolean {
        val s = scene ?: return false
        var i = 0
        for (yy in y until y + h) for (xx in x until x + w) out[i++] = s.pixel(xx, yy, frame)
        return true
    }

    override fun setScreenCache(enabled: Boolean) {}

    override fun tap(x: Int, y: Int, holdMs: Long) {
        trace.add("tap $x $y $holdMs")
    }

    override fun swipe(xs: IntArray, ys: IntArray, count: Int, durationMs: Long) {
        trace.add("swipe " + (0 until count).joinToString(" ") { "${xs[it]},${ys[it]}" } + " $durationMs")
    }

    override fun sleep(ms: Long) {
        trace.add("sleep $ms")
        frame++
        if (++sleeps >= maxSleeps) throw StopSignal()
    }

    override fun recognizeText(x: Int, y: Int, w: Int, h: Int, scale: Double): List<OcrBlock>? {
        ocrCalls++
        trace.add("ocr $x $y $w $h")
        val v = (x * 7 + y * 13 + ocrCalls * 31) % 90
        if (v % 5 == 0) return null
        val word = OcrWord(v.toString(), x, y, w, h)
        val line = OcrLine(v.toString(), x, y, w, h, listOf(word))
        return listOf(OcrBlock(v.toString(), x, y, w, h, listOf(line)))
    }

    override fun log(text: String) {
        logs.add(text)
    }

    override fun toast(text: String) {
        trace.add("toast $text")
    }

    override fun vibrate(ms: Long) {}
    override fun beep() {}

    override fun newOverlay(): Overlay = object : Overlay {
        override fun apply(spec: OverlaySpec) {
            trace.add("overlay ${spec.text}")
        }

        override fun remove() {}
        override fun takeClick(): Boolean = (++clickCalls) in clickAt
    }

    override fun saveScreenshot(x: Int, y: Int, w: Int, h: Int, name: String?): String {
        trace.add("screenshot $x $y $w $h ${name ?: "-"}")
        return "Pictures/${name ?: "auto"}.png"
    }

    override fun highlight(x: Int, y: Int, w: Int, h: Int, argb: Int, strokeWidth: Int) {}
    override fun highlightOff() {}
    override fun clipboardGet(): String? = null
    override fun clipboardSet(text: String) {}
}

/** Compile and run [src]; returns the lines the script printed. */
fun runScript(src: String, host: FakeHost = FakeHost(null)): List<String> {
    val rt = Interp(host)
    rt.run(rt.compile(src))
    return host.logs
}
