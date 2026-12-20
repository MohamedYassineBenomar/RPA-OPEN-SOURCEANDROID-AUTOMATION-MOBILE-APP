package com.rpa.console

/**
 * Finding text in a script, for the console's search bar. Case does not matter; spaces and
 * everything else must match as typed.
 */
object ScriptFind {
    /** Where [query] occurs in [text], as start offsets in order, not overlapping. */
    fun find(text: CharSequence, query: String): IntArray {
        if (query.isEmpty() || query.length > text.length) return IntArray(0)
        // Lower case letter by letter, so that offsets stay those of the text.
        val hay = lower(text)
        val needle = lower(query)
        var found = IntArray(16)
        var count = 0
        var at = hay.indexOf(needle)
        while (at >= 0) {
            if (count == found.size) found = found.copyOf(count * 2)
            found[count++] = at
            at = hay.indexOf(needle, at + needle.length)
        }
        return found.copyOf(count)
    }

    private fun lower(s: CharSequence): String {
        val out = s.toString().toCharArray()
        for (i in out.indices) out[i] = Character.toLowerCase(out[i])
        return String(out)
    }

    /** The match to start from: the first at or after [offset], else the first one. -1 if none. */
    fun nearest(starts: IntArray, offset: Int): Int {
        if (starts.isEmpty()) return -1
        var lo = 0
        var hi = starts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] < offset) lo = mid + 1 else hi = mid
        }
        return if (lo < starts.size) lo else 0
    }

    /** The next match after [current] (-1 for before it), going round at the end. */
    fun step(count: Int, current: Int, by: Int): Int =
        if (count <= 0) -1 else Math.floorMod(current + by, count)

    /**
     * Which of [count] matches to mark on screen: at most [size], around [current]. A long script
     * can have thousands of matches; marking them all would slow the editor down.
     */
    fun window(count: Int, current: Int, size: Int): IntRange {
        if (count <= 0 || size <= 0) return IntRange.EMPTY
        if (count <= size) return 0 until count
        val first = (current - size / 2).coerceIn(0, count - size)
        return first until first + size
    }
}
