package com.rpa.engine

/**
 * One activation record. Slot 0 holds the frame of the enclosing function (for closures), slot 1
 * the return value, slot 2 `this`; parameters and locals follow.
 */
typealias Frame = Array<Any?>

internal const val SLOT_PARENT = 0
internal const val SLOT_RETURN = 1
internal const val SLOT_THIS = 2
internal const val SLOT_FIRST = 3

/** Thrown to unwind the interpreter when the script is stopped (by the user or by `Sys.stop()`). */
class StopSignal : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** Shared stop flag, read by every loop iteration. */
class Control {
    @Volatile
    @JvmField
    var stop = false
}

/** Anything a script can call with `(...)`. */
interface Callable {
    fun call(rt: Interp, args: Array<Any?>): Any?
}

/** A value with methods and properties implemented in Kotlin (Point, Region, Color, ...). */
interface HostObject {
    fun typeName(): String
    fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any?
    fun getProp(rt: Interp, name: String): Any? =
        throw ScriptError("${typeName()} has no property '$name'")

    fun setProp(rt: Interp, name: String, value: Any?) {
        throw ScriptError("Cannot set '$name' on ${typeName()}")
    }
}

class NativeFn(@JvmField val name: String, @JvmField val fn: (Interp, Array<Any?>) -> Any?) : Callable {
    override fun call(rt: Interp, args: Array<Any?>): Any? = fn(rt, args)
    override fun toString() = "<fn $name>"
}

/**
 * A built-in namespace such as `Color` or `Math`: optionally constructible (`Color("#fff")`) and
 * carrying static methods (`Color.getAll(...)`) and constants (`Math.PI`).
 */
class NativeClass(
    @JvmField val name: String,
    private val ctor: ((Interp, Array<Any?>) -> Any?)?,
) : Callable, HostObject {
    private val statics = HashMap<String, (Interp, Array<Any?>) -> Any?>()
    private val consts = HashMap<String, Any?>()

    fun method(name: String, fn: (Interp, Array<Any?>) -> Any?): NativeClass {
        statics[name] = fn
        return this
    }

    fun const(name: String, value: Any?): NativeClass {
        consts[name] = value
        return this
    }

    override fun typeName() = name

    override fun call(rt: Interp, args: Array<Any?>): Any? {
        val c = ctor ?: throw ScriptError("$name cannot be called like a function")
        return c(rt, args)
    }

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        val m = statics[name] ?: throw ScriptError("${this.name} has no method '$name'")
        return m(rt, args)
    }

    override fun getProp(rt: Interp, name: String): Any? {
        if (consts.containsKey(name)) return consts[name]
        val m = statics[name] ?: throw ScriptError("${this.name} has no member '$name'")
        return NativeFn("${this.name}.$name", m)
    }

    override fun toString() = "<class $name>"
}

/** Compiled function body plus the layout of its frame. */
class FnProto(@JvmField val name: String, @JvmField val nParams: Int, @JvmField val pos: Int) {
    @JvmField var frameSize = SLOT_FIRST
    @JvmField var body: Stmt = Nop
    @JvmField var defaults: Array<Expr?>? = null

    /** Fill parameters the caller left out from their declared default values. */
    fun applyDefaults(f: Frame, passed: Int) {
        val d = defaults ?: return
        for (i in passed until nParams) {
            val e = d[i] ?: continue
            f[SLOT_FIRST + i] = e.eval(f)
        }
    }
}

class ScriptFunction(
    @JvmField val proto: FnProto,
    @JvmField val closure: Frame?,
    @JvmField val self: Any?,
) : Callable {
    override fun call(rt: Interp, args: Array<Any?>): Any? = invoke(self, args)

    fun invoke(self: Any?, args: Array<Any?>): Any? {
        val p = proto
        val nf = arrayOfNulls<Any?>(p.frameSize)
        nf[SLOT_PARENT] = closure
        nf[SLOT_THIS] = self
        val n = if (args.size < p.nParams) args.size else p.nParams
        System.arraycopy(args, 0, nf, SLOT_FIRST, n)
        if (n < p.nParams) p.applyDefaults(nf, n)
        p.body.exec(nf)
        return nf[SLOT_RETURN]
    }

    fun bind(self: Any?) = ScriptFunction(proto, closure, self)

    override fun toString() = "<fn ${proto.name}>"
}

class ScriptClass(
    @JvmField val name: String,
    @JvmField val superClass: ScriptClass?,
) : Callable, HostObject {
    @JvmField val methods = HashMap<String, ScriptFunction>()
    @JvmField val statics = HashMap<String, Any?>()
    @JvmField var fieldInit: ScriptFunction? = null

    fun findMethod(name: String): ScriptFunction? {
        var c: ScriptClass? = this
        while (c != null) {
            c.methods[name]?.let { return it }
            c = c.superClass
        }
        return null
    }

    private fun initFields(inst: ScriptInstance) {
        superClass?.initFields(inst)
        fieldInit?.invoke(inst, EMPTY_ARGS)
    }

    override fun call(rt: Interp, args: Array<Any?>): Any? {
        val inst = ScriptInstance(this)
        initFields(inst)
        findMethod("init")?.invoke(inst, args)
        return inst
    }

    override fun typeName() = name

    override fun callMethod(rt: Interp, name: String, args: Array<Any?>): Any? {
        var c: ScriptClass? = this
        while (c != null) {
            if (c.statics.containsKey(name)) {
                val m = c.statics[name]
                if (m is ScriptFunction) return m.invoke(null, args)
                if (m is Callable) return m.call(rt, args)
                throw ScriptError("'$name' on class ${this.name} is not a function")
            }
            c = c.superClass
        }
        throw ScriptError("Class ${this.name} has no static method '$name'")
    }

    override fun getProp(rt: Interp, name: String): Any? {
        var c: ScriptClass? = this
        while (c != null) {
            if (c.statics.containsKey(name)) return c.statics[name]
            c = c.superClass
        }
        throw ScriptError("Class ${this.name} has no static member '$name'")
    }

    override fun setProp(rt: Interp, name: String, value: Any?) {
        statics[name] = value
    }

    override fun toString() = "<class $name>"
}

class ScriptInstance(@JvmField val cls: ScriptClass) {
    @JvmField val fields = HashMap<String, Any?>()

    override fun toString(): String {
        val m = cls.findMethod("toString")
        if (m != null) return Values.str(m.invoke(this, EMPTY_ARGS))
        return "<${cls.name}>"
    }
}

/** The script's growable array. */
class ScriptArray(@JvmField var data: Array<Any?>, @JvmField var size: Int) {
    constructor() : this(arrayOfNulls<Any?>(8), 0)
    constructor(capacity: Int) : this(arrayOfNulls<Any?>(if (capacity < 4) 4 else capacity), 0)

    fun push(v: Any?) {
        if (size == data.size) data = data.copyOf(size + (size shr 1) + 8)
        data[size++] = v
    }

    fun pop(): Any? {
        if (size == 0) return null
        val v = data[--size]
        data[size] = null
        return v
    }

    fun removeAt(i: Int): Any? {
        val v = data[i]
        System.arraycopy(data, i + 1, data, i, size - i - 1)
        data[--size] = null
        return v
    }

    fun insert(i: Int, v: Any?) {
        if (size == data.size) data = data.copyOf(size + (size shr 1) + 8)
        System.arraycopy(data, i, data, i + 1, size - i)
        data[i] = v
        size++
    }

    /** Assign at [i], growing the array (padding with null) when [i] is past the end. */
    fun setGrow(i: Int, v: Any?) {
        if (i >= data.size) data = data.copyOf(maxOf(i + 1, size + (size shr 1) + 8))
        data[i] = v
        if (i >= size) size = i + 1
    }

    fun clear() {
        java.util.Arrays.fill(data, 0, size, null)
        size = 0
    }

    fun toList(): List<Any?> = data.asList().subList(0, size)

    override fun toString(): String = Values.arrayStr(this, 0)

    companion object {
        fun of(items: Collection<Any?>): ScriptArray {
            val a = ScriptArray(items.size)
            for (x in items) a.push(x)
            return a
        }
    }
}

@JvmField
val EMPTY_ARGS: Array<Any?> = arrayOfNulls(0)

/** Boxed numbers for the integers scripts use most, so arithmetic rarely allocates. */
object Nums {
    private const val LO = -1024
    private const val HI = 66560
    private val cache: Array<Any> = Array(HI - LO) { (it + LO).toDouble() }

    @JvmStatic
    fun box(d: Double): Any {
        val i = d.toInt()
        if (i >= LO && i < HI && i.toDouble() == d) return cache[i - LO]
        return d
    }

    @JvmStatic
    fun box(i: Int): Any = if (i >= LO && i < HI) cache[i - LO] else i.toDouble()
}

object Values {
    @JvmField val TRUE: Any = java.lang.Boolean.TRUE
    @JvmField val FALSE: Any = java.lang.Boolean.FALSE

    @JvmStatic
    fun bool(b: Boolean): Any = if (b) TRUE else FALSE

    /** Only `null` and `false` are falsy; `0` and `""` count as true. */
    @JvmStatic
    fun truthy(v: Any?): Boolean = v != null && (v !is Boolean || v)

    @JvmStatic
    fun equal(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a is Double) return b is Double && a.toDouble() == b.toDouble()
        return a == b
    }

    @JvmStatic
    fun numStr(d: Double): String {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return d.toLong().toString()
        return d.toString()
    }

    @JvmStatic
    fun str(v: Any?): String = when (v) {
        null -> "null"
        is String -> v
        is Double -> numStr(v)
        is Boolean -> if (v) "true" else "false"
        else -> v.toString()
    }

    fun arrayStr(a: ScriptArray, depth: Int): String {
        if (depth > 3) return "[...]"
        val sb = StringBuilder("[")
        val shown = if (a.size > 200) 200 else a.size
        for (i in 0 until shown) {
            if (i > 0) sb.append(", ")
            val v = a.data[i]
            when (v) {
                is ScriptArray -> sb.append(arrayStr(v, depth + 1))
                is String -> sb.append('"').append(v).append('"')
                else -> sb.append(str(v))
            }
        }
        if (shown < a.size) sb.append(", … ").append(a.size - shown).append(" more")
        return sb.append(']').toString()
    }

    @JvmStatic
    fun typeName(v: Any?): String = when (v) {
        null -> "null"
        is Double -> "number"
        is String -> "string"
        is Boolean -> "bool"
        is ScriptArray -> "array"
        is ScriptFunction, is NativeFn -> "function"
        is ScriptInstance -> v.cls.name
        is HostObject -> v.typeName()
        else -> v.javaClass.simpleName
    }

    /** Short rendering of a value for error messages. */
    fun brief(v: Any?): String {
        val s = when (v) {
            is String -> "\"" + v + "\""
            else -> str(v)
        }
        return if (s.length > 40) s.substring(0, 40) + "…" else s
    }
}

// ----- argument helpers used by the built-in library ------------------------------------------

internal fun Array<Any?>.arg(i: Int): Any? = if (i < size) this[i] else null

internal fun Array<Any?>.num(i: Int, what: String): Double {
    val v = arg(i)
    if (v is Double) return v
    if (v is String) v.trim().toDoubleOrNull()?.let { return it }
    if (v is Boolean) return if (v) 1.0 else 0.0
    throw ScriptError("$what must be a number, got ${Values.typeName(v)}")
}

internal fun Array<Any?>.numOr(i: Int, default: Double): Double {
    val v = arg(i) ?: return default
    if (v is Double) return v
    if (v is String) return v.trim().toDoubleOrNull() ?: default
    if (v is Boolean) return if (v) 1.0 else 0.0
    return default
}

internal fun Array<Any?>.int(i: Int, what: String): Int = num(i, what).toInt()
internal fun Array<Any?>.intOr(i: Int, default: Int): Int = numOr(i, default.toDouble()).toInt()
internal fun Array<Any?>.str(i: Int): String = Values.str(arg(i))
internal fun Array<Any?>.boolOr(i: Int, default: Boolean): Boolean {
    val v = arg(i) ?: return default
    if (v is Boolean) return v
    if (v is Double) return v != 0.0
    return true
}
