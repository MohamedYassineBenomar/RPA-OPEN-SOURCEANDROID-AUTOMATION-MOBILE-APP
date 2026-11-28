package com.rpa.engine

/**
 * Compiles and runs one script against a [ScriptHost].
 *
 * Typical use: `val p = interp.compile(text)` (throws [ScriptError] with line and column for
 * syntax problems), then `interp.run(p)` on a worker thread. [stop] may be called from any thread.
 */
class Interp(@JvmField val host: ScriptHost) {
    @JvmField val ctl = Control()
    @JvmField val random = java.util.Random()

    private var source = ""
    private var startNanos = System.nanoTime()
    private val overlays = ArrayList<Overlay>()
    private val builtins: Map<String, Any?> = Api.builtins()

    // Scratch buffers reused by pixel reads so a busy loop does not churn memory.
    @JvmField internal var bufX = IntArray(0)
    @JvmField internal var bufY = IntArray(0)
    @JvmField internal var bufC = IntArray(0)

    /** Text shown when the script ends, settable from the script with `Env.setMessageStop`. */
    @JvmField var stopMessage: String? = null

    /** Parses and resolves [src]. Throws a located [ScriptError] when the script is not valid. */
    fun compile(src: String): Program {
        source = src
        try {
            val tokens = Lexer(src).tokenize()
            val tree = Parser(tokens).parseProgram()
            return Compiler(this, builtins, Api.UNSUPPORTED).compile(tree, src)
        } catch (e: ScriptError) {
            throw e.locate(src)
        } catch (e: StackOverflowError) {
            throw ScriptError("The script is nested too deeply to read")
        }
    }

    /**
     * Runs the program to its end. Returns true when the script finished by itself and false when
     * it was stopped. Throws a located [ScriptError] when the script fails.
     */
    fun run(p: Program): Boolean {
        source = p.source
        startNanos = System.nanoTime()
        try {
            p.body.exec(p.globals)
            return !ctl.stop
        } catch (e: StopSignal) {
            return false
        } catch (e: ScriptError) {
            throw e.locate(p.source)
        } catch (e: StackOverflowError) {
            throw ScriptError("Too much recursion (stack overflow)")
        } catch (e: OutOfMemoryError) {
            throw ScriptError("The script ran out of memory")
        } finally {
            cleanup()
        }
    }

    /** Asks the running script to stop at the next loop iteration or blocking call. */
    fun stop() {
        ctl.stop = true
    }

    fun elapsedMs(): Long = (System.nanoTime() - startNanos) / 1_000_000

    internal fun track(o: Overlay) {
        synchronized(overlays) { overlays.add(o) }
    }

    internal fun untrack(o: Overlay) {
        synchronized(overlays) { overlays.remove(o) }
    }

    private fun cleanup() {
        val copy = synchronized(overlays) { ArrayList(overlays).also { overlays.clear() } }
        for (o in copy) {
            try {
                o.remove()
            } catch (_: RuntimeException) {
            }
        }
        try {
            host.highlightOff()
            host.setScreenCache(false)
        } catch (_: RuntimeException) {
        }
    }

    internal fun warn(msg: String, pos: Int) {
        val lc = ScriptError.lineCol(source, pos)
        host.log("Warning (line ${lc.first}, column ${lc.second}): $msg")
    }

    internal fun checkStop() {
        if (ctl.stop) throw StopSignal()
    }

    // ----- dynamic dispatch -----------------------------------------------------------------------

    internal fun invokeMethod(o: Any?, name: String, args: Array<Any?>): Any? {
        if (o is ScriptArray) return Arrays.call(this, o, name, args)
        if (o is String) return Strings.call(this, o, name, args)
        if (o is HostObject) return o.callMethod(this, name, args)
        if (o is ScriptInstance) {
            val field = o.fields[name]
            if (field != null) {
                if (field is Callable) return field.call(this, args)
                throw ScriptError("'$name' on ${o.cls.name} is a ${Values.typeName(field)}, not a function")
            }
            val m = o.cls.findMethod(name) ?: throw ScriptError("${o.cls.name} has no method '$name'")
            return m.invoke(o, args)
        }
        if (o is Double) return Numbers.call(o, name, args)
        if (o == null) throw ScriptError("Cannot call '$name' on null")
        if (o is Callable && (name == "call" || name == "invoke")) return o.call(this, args)
        if (name == "toString") return Values.str(o)
        throw ScriptError("A ${Values.typeName(o)} has no method '$name'")
    }

    internal fun getProp(o: Any?, name: String): Any? {
        if (o is ScriptInstance) {
            if (o.fields.containsKey(name)) return o.fields[name]
            val m = o.cls.findMethod(name)
            if (m != null) return m.bind(o)
            return null
        }
        if (o is ScriptArray) {
            if (name == "size" || name == "length") return Nums.box(o.size)
            throw ScriptError("An array has no property '$name' (did you mean .size?)")
        }
        if (o is String) {
            if (name == "length" || name == "size") return Nums.box(o.length)
            throw ScriptError("A string has no property '$name'")
        }
        if (o is HostObject) return o.getProp(this, name)
        if (o == null) throw ScriptError("Cannot read '$name' of null")
        throw ScriptError("A ${Values.typeName(o)} has no property '$name'")
    }

    internal fun setProp(o: Any?, name: String, v: Any?) {
        if (o is ScriptInstance) {
            o.fields[name] = v
            return
        }
        if (o is HostObject) {
            o.setProp(this, name, v)
            return
        }
        if (o == null) throw ScriptError("Cannot set '$name' on null")
        throw ScriptError("Cannot set '$name' on a ${Values.typeName(o)}")
    }

    companion object {
        /** Turns an unexpected JVM exception from library code into words a script author can use. */
        fun describe(e: Throwable): String = when (e) {
            is IndexOutOfBoundsException -> "index out of range"
            is NumberFormatException -> "not a valid number"
            is ClassCastException -> "wrong kind of value"
            is java.util.regex.PatternSyntaxException -> "invalid pattern: ${e.description}"
            is ArithmeticException -> "arithmetic error"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
