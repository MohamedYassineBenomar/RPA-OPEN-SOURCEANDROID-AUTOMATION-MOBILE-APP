package com.rpa.engine

/** A problem found in a script, with the place it was found. */
class ScriptError(message: String, @JvmField var pos: Int = -1) : RuntimeException(message) {
    @JvmField var line = 0
    @JvmField var col = 0
    @JvmField var excerpt: String? = null
    private val traceNames = ArrayList<String>(4)
    private val tracePos = ArrayList<Int>(4)
    private var traceText: List<String> = emptyList()

    /** Script errors are raised often enough that a JVM stack trace is wasted work. */
    override fun fillInStackTrace(): Throwable = this

    /** Records that the error passed through function [name], called from [callPos]. */
    fun addTrace(name: String, callPos: Int) {
        if (traceNames.size < 10) {
            traceNames.add(name)
            tracePos.add(callPos)
        }
    }

    /** Fill line, column and a source excerpt from [pos]; safe to call more than once. */
    fun locate(source: String): ScriptError {
        if (line != 0) return this
        if (pos >= 0) {
            val lc = lineCol(source, pos)
            line = lc.first
            col = lc.second
            val p = pos.coerceIn(0, source.length)
            val from = (p - 32).coerceAtLeast(0)
            val to = (p + 32).coerceAtMost(source.length)
            val head = source.substring(from, p).replace('\n', ' ').replace('\r', ' ')
            val tail = source.substring(p, to).replace('\n', ' ').replace('\r', ' ')
            excerpt = (if (from > 0) "…" else "") + head + "▶" + tail + (if (to < source.length) "…" else "")
        }
        traceText = traceNames.indices.map { i ->
            val lc = lineCol(source, tracePos[i])
            "${traceNames[i]}() called at line ${lc.first}, column ${lc.second}"
        }
        return this
    }

    /** One readable block: what went wrong, where, and the call chain that led there. */
    fun describe(): String {
        val sb = StringBuilder(message ?: "Script error")
        if (line > 0) sb.append("\n  at line ").append(line).append(", column ").append(col)
        excerpt?.let { sb.append("\n  near: ").append(it) }
        for (t in traceText) sb.append("\n  in ").append(t)
        return sb.toString()
    }

    companion object {
        fun lineCol(source: String, pos: Int): Pair<Int, Int> {
            val p = pos.coerceIn(0, source.length)
            var ln = 1
            var lineStart = 0
            for (i in 0 until p) {
                if (source[i] == '\n') {
                    ln++
                    lineStart = i + 1
                }
            }
            return Pair(ln, p - lineStart + 1)
        }
    }
}
