package com.rpa.engine

import java.util.regex.Pattern

/** Methods available on string values. Names follow Macrorify's `Str` (thin wrappers over Java). */
internal object Strings {
    private val CHARS = Array(128) { it.toChar().toString() }

    fun charStr(c: Char): String = if (c.code < 128) CHARS[c.code] else c.toString()

    fun call(rt: Interp, s: String, name: String, a: Array<Any?>): Any? {
        when (name) {
            "charAt" -> {
                val i = a.int(0, "charAt index")
                return if (i < 0 || i >= s.length) "" else charStr(s[i])
            }
            "length", "size" -> return Nums.box(s.length)
            "indexOf" -> return Nums.box(s.indexOf(a.str(0), a.intOr(1, 0)))
            "lastIndexOf" -> return Nums.box(
                if (a.size > 1) s.lastIndexOf(a.str(0), a.int(1, "start")) else s.lastIndexOf(a.str(0))
            )
            "contains", "includes" -> return Values.bool(s.contains(a.str(0)))
            "startsWith" -> return Values.bool(s.startsWith(a.str(0)))
            "endsWith" -> return Values.bool(s.endsWith(a.str(0)))
            "subString", "substring", "substr", "slice" -> {
                var from = a.intOr(0, 0)
                var to = a.intOr(1, s.length)
                if (from < 0) from = if (name == "slice") (s.length + from).coerceAtLeast(0) else 0
                if (to < 0) to = if (name == "slice") (s.length + to).coerceAtLeast(0) else 0
                if (name == "substr") to = from + a.intOr(1, s.length - from)
                if (to > s.length) to = s.length
                return if (from >= to) "" else s.substring(from, to)
            }
            "toLowerCase", "lower" -> return s.lowercase()
            "toUpperCase", "upper" -> return s.uppercase()
            "trim" -> return s.trim()
            "concat" -> {
                val sb = StringBuilder(s)
                for (x in a) sb.append(Values.str(x))
                return sb.toString()
            }
            "compare", "compareTo" -> return Nums.box(s.compareTo(a.str(0)))
            "equals" -> return Values.bool(a.arg(0) is String && s == a.arg(0))
            "equalsIgnoreCase" -> return Values.bool(s.equals(a.str(0), ignoreCase = true))
            "isEmpty" -> return Values.bool(s.isEmpty())
            "matches" -> return Values.bool(Pattern.compile(a.str(0)).matcher(s).matches())
            "replace" -> return s.replace(a.str(0), a.str(1))
            "replaceAll" -> return Pattern.compile(a.str(0)).matcher(s).replaceAll(a.str(1))
            "replaceFirst" -> return Pattern.compile(a.str(0)).matcher(s).replaceFirst(a.str(1))
            "split" -> {
                val out = ScriptArray()
                val sep = a.str(0)
                if (sep.isEmpty()) {
                    for (ch in s) out.push(charStr(ch))
                } else {
                    for (part in Pattern.compile(sep).split(s)) out.push(part)
                }
                return out
            }
            "toArray", "chars" -> {
                val out = ScriptArray(s.length)
                for (ch in s) out.push(charStr(ch))
                return out
            }
            "charCodeAt", "codeAt" -> {
                val i = a.intOr(0, 0)
                return if (i < 0 || i >= s.length) null else Nums.box(s[i].code)
            }
            "repeat" -> {
                val n = a.intOr(0, 1).coerceIn(0, 100_000)
                val sb = StringBuilder(s.length * n)
                for (i in 0 until n) sb.append(s)
                return sb.toString()
            }
            "toNumber", "toNum" -> return s.trim().toDoubleOrNull()?.let { Nums.box(it) } ?: a.arg(0)
            "toString" -> return s
        }
        throw ScriptError("A string has no method '$name'")
    }

    /** Similarity of two strings as a percentage (0..100), used by `Str.lockMatch`. */
    fun lockMatch(s: String, t: String): Double {
        if (s.isEmpty() && t.isEmpty()) return 100.0
        val longest = maxOf(s.length, t.length)
        var prev = IntArray(t.length + 1) { it }
        var cur = IntArray(t.length + 1)
        for (i in 1..s.length) {
            cur[0] = i
            for (j in 1..t.length) {
                val cost = if (s[i - 1] == t[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return (longest - prev[t.length]) * 100.0 / longest
    }

    /** `Str.format("%d items", 3)`: Java formatting, with whole numbers usable for %d. */
    fun format(fmt: String, a: Array<Any?>, from: Int): String {
        val args = arrayOfNulls<Any?>((a.size - from).coerceAtLeast(0))
        for (i in args.indices) {
            val v = a[from + i]
            args[i] = if (v is Double && v == Math.rint(v) && Math.abs(v) < 9e15) v.toLong() else v
        }
        return try {
            String.format(fmt, *args)
        } catch (e: java.util.IllegalFormatException) {
            // %f given a whole number, %d given a fraction, ... : retry with plain doubles.
            val raw = arrayOfNulls<Any?>(args.size)
            for (i in raw.indices) raw[i] = a[from + i]
            try {
                String.format(fmt, *raw)
            } catch (e2: java.util.IllegalFormatException) {
                throw ScriptError("Str.format: the values do not match the format \"$fmt\"")
            }
        }
    }
}

/** A key/value collection (`Map()` in scripts). Keys are numbers or strings. */
class ScriptMap : HostObject {
    @JvmField val map = LinkedHashMap<Any?, Any?>()

    override fun typeName() = "Map"

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        when (name) {
            "put", "set", "add" -> {
                map[Values.mapKey(args.arg(0))] = args.arg(1)
                return this
            }
            "get" -> {
                val k = Values.mapKey(args.arg(0))
                return if (map.containsKey(k)) map[k] else args.arg(1)
            }
            "containsKey", "has", "contains" -> return Values.bool(map.containsKey(Values.mapKey(args.arg(0))))
            "remove", "delete" -> return map.remove(Values.mapKey(args.arg(0)))
            "size", "length" -> return Nums.box(map.size)
            "isEmpty" -> return Values.bool(map.isEmpty())
            "clear" -> {
                map.clear()
                return this
            }
            "keys" -> return ScriptArray.of(map.keys)
            "values" -> return ScriptArray.of(map.values)
            "toString" -> return toString()
        }
        throw ScriptError("A Map has no method '$name'")
    }

    override fun getProp(rt: Interp, name: String): Any? {
        if (name == "size" || name == "length") return Nums.box(map.size)
        val k: Any? = name
        return map[k]
    }

    override fun setProp(rt: Interp, name: String, value: Any?) {
        map[name] = value
    }

    override fun toString(): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in map) {
            if (!first) sb.append(", ")
            first = false
            sb.append(Values.str(k)).append(": ").append(if (v is String) "\"$v\"" else Values.str(v))
        }
        return sb.append('}').toString()
    }
}

internal fun Values.mapKey(v: Any?): Any? = v

internal object Numbers {
    fun call(d: Double, name: String, a: Array<Any?>): Any? {
        when (name) {
            "toString" -> return Values.numStr(d)
            "toFixed" -> return String.format(java.util.Locale.US, "%.${a.intOr(0, 0).coerceIn(0, 20)}f", d)
            "toInt", "floor" -> return Nums.box(Math.floor(d))
            "round" -> return Nums.box(Math.rint(d))
            "abs" -> return Nums.box(Math.abs(d))
        }
        throw ScriptError("A number has no method '$name'")
    }
}

/** Methods available on array values. */
internal object Arrays {
    private fun index(a: Array<Any?>, i: Int, size: Int, what: String): Int {
        val idx = a.int(i, "$what index")
        if (idx < 0 || idx >= size) throw ScriptError("$what: index $idx is outside 0..${size - 1}")
        return idx
    }

    private fun callFn(rt: Interp, fn: Any?, vararg args: Any?): Any? {
        val c = fn as? Callable ?: throw ScriptError("Expected a function but got ${Values.typeName(fn)}")
        @Suppress("UNCHECKED_CAST")
        return c.call(rt, args as Array<Any?>)
    }

    fun call(rt: Interp, arr: ScriptArray, name: String, a: Array<Any?>): Any? {
        when (name) {
            "push", "add", "append" -> {
                if (a.size == 1) arr.push(a[0]) else for (x in a) arr.push(x)
                return Nums.box(arr.size)
            }
            "pop" -> return arr.pop()
            "size", "length" -> return Nums.box(arr.size)
            "removeAt" -> {
                arr.removeAt(index(a, 0, arr.size, "removeAt"))
                return Nums.box(arr.size)
            }
            "remove" -> {
                // remove(value): drop the first equal element
                for (i in 0 until arr.size) {
                    if (Values.equal(arr.data[i], a.arg(0))) {
                        arr.removeAt(i)
                        return Values.TRUE
                    }
                }
                return Values.FALSE
            }
            "get" -> {
                val i = a.int(0, "index")
                return if (i >= 0 && i < arr.size) arr.data[i] else null
            }
            "set" -> {
                arr.data[index(a, 0, arr.size, "set")] = a.arg(1)
                return a.arg(1)
            }
            "insert", "insertAt" -> {
                val i = a.int(0, "insert index")
                if (i < 0 || i > arr.size) throw ScriptError("insert: index $i is outside 0..${arr.size}")
                arr.insert(i, a.arg(1))
                return Nums.box(arr.size)
            }
            "shift" -> return if (arr.size == 0) null else arr.removeAt(0)
            "unshift" -> {
                arr.insert(0, a.arg(0))
                return Nums.box(arr.size)
            }
            "clear" -> {
                arr.clear()
                return arr
            }
            "isEmpty" -> return Values.bool(arr.size == 0)
            "first" -> return if (arr.size == 0) null else arr.data[0]
            "last" -> return if (arr.size == 0) null else arr.data[arr.size - 1]
            "contains", "includes" -> {
                for (i in 0 until arr.size) if (Values.equal(arr.data[i], a.arg(0))) return Values.TRUE
                return Values.FALSE
            }
            "indexOf" -> {
                for (i in 0 until arr.size) if (Values.equal(arr.data[i], a.arg(0))) return Nums.box(i)
                return Nums.box(-1)
            }
            "join" -> {
                val sep = if (a.isEmpty()) "," else a.str(0)
                val sb = StringBuilder()
                for (i in 0 until arr.size) {
                    if (i > 0) sb.append(sep)
                    sb.append(Values.str(arr.data[i]))
                }
                return sb.toString()
            }
            "reverse" -> {
                var i = 0
                var j = arr.size - 1
                while (i < j) {
                    val t = arr.data[i]
                    arr.data[i] = arr.data[j]
                    arr.data[j] = t
                    i++
                    j--
                }
                return arr
            }
            "slice", "subArray" -> {
                var from = a.intOr(0, 0)
                var to = a.intOr(1, arr.size)
                if (from < 0) from = (arr.size + from).coerceAtLeast(0)
                if (to < 0) to = (arr.size + to).coerceAtLeast(0)
                if (to > arr.size) to = arr.size
                val out = ScriptArray((to - from).coerceAtLeast(0))
                for (i in from until to) out.push(arr.data[i])
                return out
            }
            "concat" -> {
                val out = ScriptArray(arr.size + 8)
                for (i in 0 until arr.size) out.push(arr.data[i])
                for (x in a) {
                    if (x is ScriptArray) for (i in 0 until x.size) out.push(x.data[i]) else out.push(x)
                }
                return out
            }
            "copy", "clone" -> {
                val out = ScriptArray(arr.size)
                for (i in 0 until arr.size) out.push(arr.data[i])
                return out
            }
            "sort" -> {
                val list = ArrayList(arr.toList())
                val fn = a.arg(0)
                if (fn != null) {
                    list.sortWith { x, y ->
                        val r = callFn(rt, fn, x, y)
                        when (r) {
                            is Double -> if (r < 0) -1 else if (r > 0) 1 else 0
                            is Boolean -> if (r) -1 else 1
                            else -> 0
                        }
                    }
                } else {
                    list.sortWith { x, y ->
                        if (x is Double && y is Double) x.compareTo(y) else Values.str(x).compareTo(Values.str(y))
                    }
                }
                for (i in list.indices) arr.data[i] = list[i]
                return arr
            }
            "forEach" -> {
                var i = 0
                while (i < arr.size) {
                    rt.checkStop()
                    callFn(rt, a.arg(0), arr.data[i], Nums.box(i))
                    i++
                }
                return null
            }
            "map" -> {
                val out = ScriptArray(arr.size)
                var i = 0
                while (i < arr.size) {
                    rt.checkStop()
                    out.push(callFn(rt, a.arg(0), arr.data[i], Nums.box(i)))
                    i++
                }
                return out
            }
            "filter" -> {
                val out = ScriptArray()
                var i = 0
                while (i < arr.size) {
                    rt.checkStop()
                    val v = arr.data[i]
                    if (Values.truthy(callFn(rt, a.arg(0), v, Nums.box(i)))) out.push(v)
                    i++
                }
                return out
            }
            "toString" -> return arr.toString()
        }
        throw ScriptError("An array has no method '$name'")
    }
}
