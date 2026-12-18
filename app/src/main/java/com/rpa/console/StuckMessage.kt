package com.rpa.console

/**
 * Finds Android's "isn't responding" message in the text read from the screen, and its Wait button.
 *
 * The message looks different from phone to phone (a card in the middle with "Close app" and
 * "Wait" under each other, a sheet at the bottom with "Wait" and "OK" side by side), so it is
 * recognised by its words alone: the fixed words of its title, and a Wait button below them.
 */
object StuckMessage {
    /** A piece of text on the screen, with its box in screen pixels. A line knows its words. */
    class Text(val text: String, val x: Int, val y: Int, val w: Int, val h: Int, val words: List<Text> = emptyList())

    /** Where to press Wait. */
    class Found(val x: Int, val y: Int)

    /** [s] as lower-case letters and digits only: spacing, apostrophes and case differ between readings. */
    fun letters(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) if (c.isLetterOrDigit()) b.append(c.lowercaseChar())
        return b.toString()
    }

    /** The fixed words of a title template such as "%1$s isn't responding", as [letters]. */
    fun phrase(template: String): String =
        template.split(PLACEHOLDER).map { letters(it) }.maxByOrNull { it.length } ?: ""

    /**
     * Looks for the message. [blocks] and [lines] are what was read from the screen, [phrases] the
     * title's fixed words and [waits] the Wait button's label, all as [letters]. The button has to be
     * a short line of its own, below the title and not far from it.
     */
    fun find(
        blocks: List<Text>, lines: List<Text>, phrases: Collection<String>, waits: Collection<String>, screenH: Int,
    ): Found? {
        val usable = phrases.filter { it.length >= MIN_PHRASE }
        var best: Text? = null
        var bestGap = Int.MAX_VALUE
        for (title in blocks) {
            val t = letters(title.text)
            if (usable.none { t.contains(it) }) continue
            for (line in lines) {
                val button = waitIn(line, waits) ?: continue
                val gap = button.y - title.y
                if (gap <= 0 || gap > screenH * MAX_BELOW) continue
                if (gap < bestGap) {
                    best = button
                    bestGap = gap
                }
            }
        }
        val b = best ?: return null
        return Found(b.x + b.w / 2, b.y + b.h / 2)
    }

    /** The Wait button in [line]: the whole line, or one of its two or three words ("Wait   OK"). */
    private fun waitIn(line: Text, waits: Collection<String>): Text? {
        val whole = letters(line.text)
        if (whole.isEmpty()) return null
        if (whole in waits) return line
        if (line.words.size in 2..3) {
            for (w in line.words) if (letters(w.text) in waits) return w
        }
        return null
    }

    private val PLACEHOLDER = Regex("""%(\d+\$)?[sd]""")

    /** Shorter fixed words than this would be found in ordinary text. */
    private const val MIN_PHRASE = 6

    /** The button is at most this share of the screen's height below the title. */
    private const val MAX_BELOW = 0.45
}
