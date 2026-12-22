package com.rpa.console

import com.rpa.console.StuckMessage.Text

/**
 * Finds windows the phone itself puts over the app on screen ("Less than 10% of battery
 * remaining"), and the button that closes them without changing anything.
 *
 * These are windows, not notifications, so Do Not Disturb does not hold them back. They are found
 * in the screen's picture in two ways:
 *  - by their looks ([findSheet]): Xiaomi's HyperOS and MIUI show all of them as the same sheet, a
 *    card with a grey button on the left that changes nothing (Got it, Cancel, Wait) and a blue one
 *    on the right that does something (Battery saver, OK). That holds in every language;
 *  - by their words ([findByWords]): the well-known messages of other phones.
 * The blue button is never the answer when there is a grey one.
 */
object PhonePopup {
    /** The colour at a point of the picture, as 0xRRGGBB (anything above that is ignored). */
    fun interface Pixels {
        fun at(x: Int, y: Int): Int
    }

    class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left + 1
        val height get() = bottom - top + 1
        val x get() = (left + right) / 2
        val y get() = (top + bottom) / 2
        fun holds(px: Int, py: Int) = px in left..right && py in top..bottom
    }

    /**
     * A sheet of the phone. [button] is the one to press. [harmless] is true for a grey button next to
     * or under a blue one; a blue button that is the only one is pressed only if its label is a
     * harmless one ([isHarmless]).
     */
    class Sheet(val button: Box, val harmless: Boolean)

    /** A message recognised by its words: its [title] and where to press. */
    class Message(val title: String, val label: String, val x: Int, val y: Int)

    /** Looks for the phone's own sheet in a picture of [w] by [h]. Reads about 2,000 points. */
    fun findSheet(p: Pixels, w: Int, h: Int): Sheet? {
        if (w < 200 || h < 200) return null
        val long = Math.max(w, h)
        val minH = long * MIN_BUTTON_H / 1000
        val maxH = long * MAX_BUTTON_H / 1000
        val stepY = Math.max(1, minH / 3)
        var y = h * SEARCH_FROM / 100
        while (y < h) {
            for (i in 1 until COLUMNS) {
                val x = w * i / COLUMNS
                if (!isBlue(p.at(x, y))) continue
                val blue = button(p, x, y, w, h, minH, maxH) ?: continue
                sheetAround(p, blue, w, h)?.let { return it }
            }
            y += stepY
        }
        return null
    }

    /** The blue button is known: is there a card around it, and which is its harmless button? */
    private fun sheetAround(p: Pixels, blue: Box, w: Int, h: Int): Sheet? {
        val gap = blue.height
        // The card shows on all sides of the button.
        val card = p.at(blue.x, blue.bottom + gap / 6)
        if (!isPlain(card)) return null
        for (at in listOf(p.at(blue.x, blue.top - gap / 8), p.at(blue.right + gap / 6, blue.y), p.at(blue.left - gap / 10, blue.y))) {
            if (!same(at, card)) return null
        }
        // It is a card and not a whole page: the darkened app shows beside it.
        if (same(p.at(w / 200, blue.y), card) || same(p.at(w - 1 - w / 200, blue.y), card)) return null

        // Side by side: grey, then blue, equally large.
        val left = grey(p, card, blue.left - gap / 10, blue, w, h, stepX = -1, stepY = 0)
        if (left != null) return if (alike(left, blue) && Math.abs(left.y - blue.y) <= gap / 10) Sheet(left, true) else null
        // Under each other: the lowest grey one closes the sheet.
        var last: Box? = null
        var from = blue
        for (n in 0 until MAX_STACK) {
            val below = grey(p, card, from.bottom + gap / 10, from, w, h, stepX = 0, stepY = 1) ?: break
            if (!alike(below, blue)) break
            last = below
            from = below
        }
        if (last != null) return Sheet(last, true)
        // On its own: a wide button in the middle of the screen.
        val middle = Math.abs(blue.x - w / 2) <= w / 20 && blue.width >= blue.height * 4
        return if (middle) Sheet(blue, false) else null
    }

    /**
     * The grey button beside or under [next]: from the card at its edge ([from]) in the direction
     * given, across the card until its colour changes, at most about half a button away.
     */
    private fun grey(p: Pixels, card: Int, from: Int, next: Box, w: Int, h: Int, stepX: Int, stepY: Int): Box? {
        var x = if (stepX != 0) from else next.left + next.width / 10
        var y = if (stepX != 0) next.top + next.height / 5 else from
        var left = next.height * 7 / 10
        while (left-- > 0) {
            if (x < 0 || y < 0 || x >= w || y >= h) return null
            if (!same(p.at(x, y), card)) break
            x += stepX
            y += stepY
        }
        if (left <= 0) return null
        // Past the soft edge of the button.
        x += stepX * EDGE
        y += stepY * EDGE
        if (x < 0 || y >= h) return null
        val c = p.at(x, y)
        if (!isPlain(c) || same(c, card) || far(c, card) > MAX_GREY_STEP) return null
        return button(p, x, y, w, h, next.height * 8 / 10, next.height * 12 / 10)
    }

    /**
     * The button around ([x], [y]), which has its colour: measured along lines that pass above its
     * label and beside it. Null when what is there does not have a button's size.
     */
    private fun button(p: Pixels, x: Int, y: Int, w: Int, h: Int, minH: Int, maxH: Int): Box? {
        val c = p.at(x, y)
        fun isIt(px: Int, py: Int) = px in 0 until w && py in 0 until h && far(p.at(px, py), c) <= SAME
        // Up to the button's top edge, then a little way back down: above the label.
        var top = y
        while (y - top <= maxH && isIt(x, top - 1)) top--
        if (y - top > maxH) return null
        val line = top + minH / 5
        if (!isIt(x, line)) return null
        var left = x
        while (isIt(left - 1, line)) left--
        var right = x
        while (isIt(right + 1, line)) right++
        val width = right - left + 1
        if (width < minH * 2) return null
        // Down beside the label, near the left end (past the rounded corner), and the same near the right.
        val inset = Math.max(EDGE, Math.min(width / 14, minH / 3))
        val a = span(left + inset, line, maxH, ::isIt) ?: return null
        val b = span(right - inset, line, maxH, ::isIt) ?: return null
        if (Math.abs(a.first - b.first) > EDGE * 2 || Math.abs(a.last - b.last) > EDGE * 2) return null
        val height = Math.max(a.last, b.last) - Math.min(a.first, top) + 1
        if (height < minH || height > maxH) return null
        return Box(left, Math.min(a.first, top), right, Math.max(a.last, b.last))
    }

    private fun span(x: Int, y: Int, max: Int, isIt: (Int, Int) -> Boolean): IntRange? {
        if (!isIt(x, y)) return null
        var top = y
        while (y - top <= max && isIt(x, top - 1)) top--
        var bottom = y
        while (bottom - y <= max && isIt(x, bottom + 1)) bottom++
        return top..bottom
    }

    private fun alike(a: Box, b: Box) =
        Math.abs(a.width - b.width) * 100 <= b.width * 12 && Math.abs(a.height - b.height) * 100 <= b.height * 15

    private fun red(c: Int) = c shr 16 and 0xFF
    private fun green(c: Int) = c shr 8 and 0xFF
    private fun blue(c: Int) = c and 0xFF

    /** The blue of the phone's main buttons: #3482FF, a little darker (#277AF7) in dark mode. */
    private fun isBlue(c: Int) = blue(c) >= 225 && red(c) <= 80 && green(c) in 100..150

    /** White, black or a grey: no colour in it. */
    private fun isPlain(c: Int): Boolean {
        val most = Math.max(red(c), Math.max(green(c), blue(c)))
        val least = Math.min(red(c), Math.min(green(c), blue(c)))
        return most - least <= 10
    }

    /** How far apart two colours are, in the channel where they differ most. */
    private fun far(a: Int, b: Int): Int = Math.max(
        Math.abs(red(a) - red(b)), Math.max(Math.abs(green(a) - green(b)), Math.abs(blue(a) - blue(b))),
    )

    private fun same(a: Int, b: Int) = far(a, b) <= SAME

    /** Is this button's label one that only closes a message? */
    fun isHarmless(label: String): Boolean = StuckMessage.letters(label) in LABELS

    /**
     * What may be a button's label in [line]: the whole line, and, as two buttons side by side can be
     * read as one line ("NO THANKS TURN ON"), each run of words next to each other in it. A single
     * word only of a very short line: in a sentence it would mean nothing.
     */
    private fun labelsIn(line: Text): List<Text> {
        val words = line.words
        if (words.size !in 2..MAX_LABEL_LINE) return listOf(line)
        val found = arrayListOf(line)
        for (from in words.indices) {
            for (to in from until words.size) {
                if (from == to) {
                    if (words.size <= MAX_SHORT_LINE) found.add(words[from])
                    continue
                }
                val run = words.subList(from, to + 1)
                val x = run.minOf { it.x }
                val y = run.minOf { it.y }
                found.add(Text(run.joinToString(" ") { it.text }, x, y, run.maxOf { it.x + it.w } - x, run.maxOf { it.y + it.h } - y))
            }
        }
        return found
    }

    /**
     * Looks for a known message of the phone among the [lines] read from the screen: words only the
     * phone would use, and below them, not far, a button that only closes the message.
     */
    fun findByWords(lines: List<Text>, screenH: Int): Message? {
        for (title in lines) {
            val t = StuckMessage.letters(title.text)
            if (PHRASES.none { t.contains(it) }) continue
            var best: Text? = null
            var bestRank = Int.MAX_VALUE
            for (line in lines) {
                val gap = line.y - title.y
                if (gap <= 0 || gap > screenH * MAX_BELOW) continue
                for (part in labelsIn(line)) {
                    val rank = LABELS.indexOf(StuckMessage.letters(part.text))
                    if (rank in 0 until bestRank) {
                        best = part
                        bestRank = rank
                    }
                }
            }
            if (best != null) return Message(title.text, best.text, best.x + best.w / 2, best.y + best.h / 2)
        }
        return null
    }

    /** What the sheet around [button] says (its first line of text) and the button's label, for the log. */
    fun describe(lines: List<Text>, button: Box, screenH: Int): Pair<String, String> {
        val label = lines.filter { button.holds(it.x + it.w / 2, it.y + it.h / 2) }.joinToString(" ") { it.text }
        // The two labels can be read as one line: then the words on the button.
        val words = lines.flatMap { it.words }.filter { button.holds(it.x + it.w / 2, it.y + it.h / 2) }.joinToString(" ") { it.text }
        val above = lines.filter { it.y + it.h < button.top && it.y > button.top - screenH * MAX_BELOW / 2 }
        // The title is the largest text: the first of the lines about as large as the largest.
        val large = above.maxOfOrNull { it.h } ?: 0
        val title = above.sortedBy { it.y }.firstOrNull { it.h * 100 >= large * 85 && it.text.length >= 4 }
        return Pair(title?.text ?: "", if (words.isNotEmpty()) words else label)
    }

    /** The buttons are looked for from this share of the screen's height down (percent). */
    private const val SEARCH_FROM = 35

    /** ...in this many columns, less one. */
    private const val COLUMNS = 24

    /** A button's height, in thousandths of the screen's longer side. */
    private const val MIN_BUTTON_H = 32
    private const val MAX_BUTTON_H = 85

    /** So many grey buttons can be under the blue one. */
    private const val MAX_STACK = 3

    /** Two colours no further apart than this (of 255) are taken for the same. */
    private const val SAME = 5

    /** The soft edge of a button, in pixels. */
    private const val EDGE = 5

    /** The grey button is at most this much lighter or darker than the card. */
    private const val MAX_GREY_STEP = 60

    /** A message's button is at most this share of the screen's height below its words. */
    private const val MAX_BELOW = 0.45

    /** Two labels read as one line have at most this many words; of so few, one word can be a label. */
    private const val MAX_LABEL_LINE = 6
    private const val MAX_SHORT_LINE = 4

    /** Words of the phone's own messages, as [StuckMessage.letters]. */
    private val PHRASES = listOf(
        "ofbatteryremaining", "batteryremaining", "turnonbatterysaver", "batterymayrunout", "batteryislow", "lowbattery",
        "systemupdateavailable", "softwareupdateavailable", "keepsstopping", "hasnointernetaccess",
        "storagespacerunningout", "storagespaceisrunningout",
    )

    /** Buttons that only close a message, the best one first, as [StuckMessage.letters]. */
    private val LABELS = listOf(
        "gotit", "notnow", "nothanks", "later", "remindmelater", "cancel", "ignore", "dismiss", "skip", "close",
        "closeapp", "ok", "okay",
    )
}
