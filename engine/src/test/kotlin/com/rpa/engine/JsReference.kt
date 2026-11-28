package com.rpa.engine

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * An independent implementation to compare the interpreter against: the script is rewritten token
 * by token into JavaScript and run by Node.js with a small host that mirrors [FakeHost]. For the
 * subset of the language that maps one-to-one (numbers, strings, arrays, functions, loops) both
 * must produce exactly the same sequence of host calls.
 */
object JsReference {
    private val API = setOf(
        "Point", "Region", "Color", "CParam", "TParam", "OnScreenText", "Cache", "click", "wait", "print", "Math",
    )

    fun nodeAvailable(): Boolean = try {
        val p = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (e: Exception) {
        false
    }

    /** Rewrites script source as JavaScript. Script names get a `$` prefix so they cannot clash with JS. */
    fun transpile(src: String): String {
        val toks = Lexer(src).tokenize()
        val sb = StringBuilder()
        var prev: T? = null
        for (t in toks) {
            val text = when (t.type) {
                T.NUM -> t.text
                T.STR -> jsString(t.text)
                T.ID -> if (prev == T.DOT || t.text in API) t.text else "$" + t.text
                T.VAR -> "var"; T.FUN -> "function"; T.IF -> "if"; T.ELSE -> "else"; T.WHILE -> "while"
                T.FOR -> "for"; T.DO -> "do"; T.RETURN -> "return"; T.BREAK -> "break"; T.CONTINUE -> "continue"
                T.TRUE -> "true"; T.FALSE -> "false"; T.NULL -> "null"; T.AND -> "&&"; T.OR -> "||"
                T.CLASS -> "class"; T.THIS -> "this"; T.NEW -> "new"; T.STATIC -> "static"
                T.LP -> "("; T.RP -> ")"; T.LB -> "{"; T.RB -> "}"; T.LK -> "["; T.RK -> "]"
                T.COMMA -> ","; T.SEMI -> ";"; T.DOT -> "."; T.COLON -> ":"; T.QUESTION -> "?"
                T.PLUS -> "+"; T.MINUS -> "-"; T.STAR -> "*"; T.SLASH -> "/"; T.PERCENT -> "%"
                T.BANG -> "!"; T.ASSIGN -> "="; T.EQ -> "=="; T.NE -> "!="
                T.LT -> "<"; T.LE -> "<="; T.GT -> ">"; T.GE -> ">="
                T.PLUS_EQ -> "+="; T.MINUS_EQ -> "-="; T.STAR_EQ -> "*="; T.SLASH_EQ -> "/="; T.PERCENT_EQ -> "%="
                T.INC -> "++"; T.DEC -> "--"; T.ARROW -> "=>"
                T.EOF -> ""
            }
            sb.append(text).append(' ')
            prev = t.type
        }
        return sb.toString()
    }

    private fun jsString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 32) sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    /** Runs [src] under Node against [scene] and returns the host-call trace. */
    fun run(src: String, scene: Scene, maxSleeps: Int, clickAt: Set<Int>, workDir: File): List<String> {
        val js = StringBuilder()
        js.append("const LAYERS = ").append(scene.toJs()).append(";\n")
        js.append("const BG = ").append(scene.background).append(", BG_NOISE = ").append(scene.backgroundNoise).append(";\n")
        js.append("const MAX_SLEEPS = ").append(maxSleeps).append(";\n")
        js.append("const CLICK_AT = new Set(").append(clickAt.joinToString(",", "[", "]")).append(");\n")
        js.append(PRELUDE)
        js.append("function __main(){\n").append(transpile(src)).append("\n}\n")
        js.append("try { __main(); } catch (e) { if (e !== STOP) { console.log('ERROR ' + (e && e.stack || e)); } }\n")
        js.append("console.log(trace.join('\\n'));\n")
        workDir.mkdirs()
        val file = File(workDir, "reference.js")
        file.writeText(js.toString())
        val out = File(workDir, "reference.out")
        val p = ProcessBuilder("node", "--stack-size=4000", file.absolutePath)
            .redirectErrorStream(true).redirectOutput(out).start()
        if (!p.waitFor(300, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw AssertionError("node timed out")
        }
        return out.readLines().filter { it.isNotEmpty() }
    }

    private val PRELUDE = """
const STOP = {stop: true};
const trace = [];
const W = 1080, H = 2400;
let frame = 0, sleeps = 0, ocrCalls = 0, clickCalls = 0;
function clamp(v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
function shade(argb, noise, f, x, y) {
  if (noise === 0) return (argb | 0xFF000000) | 0;
  let h = Math.imul(x, 73856093) ^ Math.imul(y, 19349663) ^ Math.imul(f, 83492791);
  h ^= h >>> 13; h = Math.imul(h, 0x5bd1e995); h ^= h >>> 15;
  const span = 2 * noise + 1;
  const r = clamp(((argb >> 16) & 0xFF) + (h & 0xFF) % span - noise);
  const g = clamp(((argb >> 8) & 0xFF) + ((h >>> 8) & 0xFF) % span - noise);
  const b = clamp((argb & 0xFF) + ((h >>> 16) & 0xFF) % span - noise);
  return ((0xFF << 24) | (r << 16) | (g << 8) | b) | 0;
}
function pix(x, y, f) {
  if (x < 0 || y < 0 || x >= W || y >= H) return 0;
  for (const l of LAYERS) {
    const lx = l[0], ly = l[1], lw = l[2], lh = l[3];
    if (x < lx || y < ly || x >= lx + lw || y >= ly + lh) continue;
    if (l[7] > 0 && Math.trunc(f / l[7]) % 2 !== l[8]) continue;
    if (l[9] === 1) {
      const dx = 2 * (x - lx) + 1 - lw, dy = 2 * (y - ly) + 1 - lh;
      if (dx * dx * lh * lh + dy * dy * lw * lw > lw * lw * lh * lh) continue;
    }
    return shade(l[4], l[5], l[6] !== 0 ? f : 0, x, y);
  }
  return shade(BG, BG_NOISE, f, x, y);
}
function hostSleep(ms) { trace.push("sleep " + ms); frame++; if (++sleeps >= MAX_SLEEPS) throw STOP; }
function wait(ms) { ms = Math.trunc(ms || 0); if (ms > 0) hostSleep(ms); }
class Col {
  constructor(argb) { this.argb = argb; }
  red() { return (this.argb >> 16) & 0xFF; }
  green() { return (this.argb >> 8) & 0xFF; }
  blue() { return this.argb & 0xFF; }
}
function Point(x, y) { return {x: x, y: y}; }
function Color(s) { return new Col(parseInt(s.substring(1), 16) | 0xFF000000); }
Color.getAll = function (pts) {
  const out = new Array(pts.length);
  for (let i = 0; i < pts.length; i++) {
    const c = pix(Math.round(pts[i].x), Math.round(pts[i].y), frame);
    out[i] = c === 0 ? null : new Col(c);
  }
  return out;
};
function CParam(repeat, hold, delay, waitNext, random) {
  return {
    repeat: repeat === undefined ? 1 : repeat, hold: hold === undefined ? 0 : hold,
    delay: delay === undefined ? 0 : delay, waitNext: waitNext === undefined ? 100 : waitNext,
    random: random === undefined ? 0 : random,
  };
}
function click(p, cp) {
  if (typeof cp === "number") cp = CParam(cp);
  if (!cp) cp = CParam();
  const n = Math.max(1, Math.trunc(cp.repeat));
  for (let i = 0; i < n; i++) {
    trace.push("tap " + Math.round(p.x) + " " + Math.round(p.y) + " " + Math.max(1, Math.trunc(cp.hold)));
    if (i < n - 1 && cp.delay > 0) hostSleep(Math.trunc(cp.delay));
  }
  if (cp.waitNext > 0) hostSleep(Math.trunc(cp.waitNext));
}
const TParam = { whitelist: function (w) { return {whitelist: w}; } };
const Cache = { screen() {}, screenOff() {}, screenRefresh() {} };
function Region(x, y, w, h) {
  return {
    readAsNumber: function (tp, def) {
      ocrCalls++;
      trace.push("ocr " + Math.round(x) + " " + Math.round(y) + " " + Math.round(w) + " " + Math.round(h));
      const v = (Math.round(x) * 7 + Math.round(y) * 13 + ocrCalls * 31) % 90;
      if (v % 5 === 0) return def === undefined ? null : def;
      return v;
    },
  };
}
function OnScreenText(x, y) {
  return {
    text: "", isClickable: false, shown: false,
    setText(s) { this.text = String(s); return this; }, setTextSize() { return this; },
    setTextColor() { return this; }, setBackgroundColor() { return this; },
    clickable(b) { this.isClickable = b; return this; },
    show() { this.shown = true; trace.push("overlay " + this.text); return this; },
    getClickState() { if (!this.shown || !this.isClickable) return 0; return CLICK_AT.has(++clickCalls) ? 1 : 0; },
  };
}
function print() { }
""".trimIndent() + "\n"
}
