package com.rpa.engine

// ---------------------------------------------------------------------------------------------
// Runnable tree. Every node evaluates itself against a frame; expressions offer unboxed
// `evalD` / `evalB` paths so arithmetic and conditions do not allocate.
// ---------------------------------------------------------------------------------------------

abstract class Expr {
    /** Character offset in the source, for error messages. */
    @JvmField var pos: Int = -1

    abstract fun eval(f: Frame): Any?

    open fun evalD(f: Frame): Double {
        val v = eval(f)
        if (v is Double) return v
        throw notNumber(v)
    }

    open fun evalB(f: Frame): Boolean = Values.truthy(eval(f))

    /** True when this expression can only ever produce a number. */
    open val isNum: Boolean get() = false

    fun notNumber(v: Any?): ScriptError {
        val shown = if (v == null) "null" else "${Values.typeName(v)} ${Values.brief(v)}"
        return ScriptError("Expected a number here but got $shown", pos)
    }

    fun err(msg: String) = ScriptError(msg, pos)
}

abstract class Stmt {
    @JvmField var pos: Int = -1

    /** Runs the statement and reports how it completed: one of the `C_*` codes. */
    abstract fun exec(f: Frame): Int
}

internal const val C_NORMAL = 0
internal const val C_BREAK = 1
internal const val C_CONTINUE = 2
internal const val C_RETURN = 3

internal const val OP_ADD = 0
internal const val OP_SUB = 1
internal const val OP_MUL = 2
internal const val OP_DIV = 3
internal const val OP_MOD = 4

object Nop : Stmt() {
    override fun exec(f: Frame): Int = C_NORMAL
}

/** Nodes that read or write global slots get the globals array once compilation knows its size. */
internal interface NeedsGlobals {
    fun bind(g: Frame)
}

internal object Ops {
    fun addSlow(a: Any?, b: Any?, at: Expr): Any? {
        if (a is Double && b is Double) return Nums.box(a + b)
        if (a is String || b is String) return Values.str(a) + Values.str(b)
        if (a is ScriptArray && b is ScriptArray) {
            val out = ScriptArray(a.size + b.size)
            for (i in 0 until a.size) out.push(a.data[i])
            for (i in 0 until b.size) out.push(b.data[i])
            return out
        }
        throw at.err("Cannot add ${Values.typeName(a)} and ${Values.typeName(b)}")
    }

    fun compareSlow(a: Any?, b: Any?, at: Expr): Int {
        if (a is Double && b is Double) return a.compareTo(b)
        if (a is String && b is String) return a.compareTo(b)
        throw at.err("Cannot compare ${Values.typeName(a)} with ${Values.typeName(b)}")
    }

    fun arith(op: Int, a: Any?, b: Any?, at: Expr): Any? {
        if (op == OP_ADD) return addSlow(a, b, at)
        if (a !is Double) throw at.notNumber(a)
        if (b !is Double) throw at.notNumber(b)
        return Nums.box(
            when (op) {
                OP_SUB -> a - b
                OP_MUL -> a * b
                OP_DIV -> a / b
                else -> a % b
            }
        )
    }
}

// ----- constants and variables ------------------------------------------------------------------

internal class NumConst(@JvmField val d: Double) : Expr() {
    private val boxed: Any = Nums.box(d)
    override fun eval(f: Frame): Any? = boxed
    override fun evalD(f: Frame): Double = d
    override fun evalB(f: Frame): Boolean = true
    override val isNum: Boolean get() = true
}

internal class Const(@JvmField val v: Any?) : Expr() {
    override fun eval(f: Frame): Any? = v
}

internal class Undefined(private val name: String) : Expr() {
    override fun eval(f: Frame): Any? =
        throw err("Undefined variable '$name' — declare it with 'var $name' before using it")
}

internal class Unsupported(private val name: String) : Expr() {
    override fun eval(f: Frame): Any? =
        throw err("'$name' is part of Macrorify that this console does not support yet")
}

internal class LocalGet(@JvmField val slot: Int) : Expr() {
    override fun eval(f: Frame): Any? = f[slot]
    override fun evalD(f: Frame): Double {
        val v = f[slot]
        if (v is Double) return v
        throw notNumber(v)
    }
}

internal class GlobalGet(@JvmField val slot: Int) : Expr(), NeedsGlobals {
    @JvmField var g: Frame = EMPTY_ARGS
    override fun bind(g: Frame) {
        this.g = g
    }

    override fun eval(f: Frame): Any? = g[slot]
    override fun evalD(f: Frame): Double {
        val v = g[slot]
        if (v is Double) return v
        throw notNumber(v)
    }
}

internal class UpGet(@JvmField val depth: Int, @JvmField val slot: Int) : Expr() {
    override fun eval(f: Frame): Any? {
        var p = f
        var d = depth
        while (d > 0) {
            @Suppress("UNCHECKED_CAST")
            p = p[SLOT_PARENT] as Frame
            d--
        }
        return p[slot]
    }
}

internal class LocalSet(@JvmField val slot: Int, @JvmField val value: Expr) : Expr() {
    override fun eval(f: Frame): Any? {
        val v = value.eval(f)
        f[slot] = v
        return v
    }
}

internal class GlobalSet(@JvmField val slot: Int, @JvmField val value: Expr) : Expr(), NeedsGlobals {
    @JvmField var g: Frame = EMPTY_ARGS
    override fun bind(g: Frame) {
        this.g = g
    }

    override fun eval(f: Frame): Any? {
        val v = value.eval(f)
        g[slot] = v
        return v
    }
}

internal class UpSet(@JvmField val depth: Int, @JvmField val slot: Int, @JvmField val value: Expr) : Expr() {
    override fun eval(f: Frame): Any? {
        val v = value.eval(f)
        var p = f
        var d = depth
        while (d > 0) {
            @Suppress("UNCHECKED_CAST")
            p = p[SLOT_PARENT] as Frame
            d--
        }
        p[slot] = v
        return v
    }
}

/**
 * `x = x + c` on a local variable, with a number `c`: the same as `LocalSet(slot, Add(LocalGet(slot), c))`
 * in one step. [general] (that Add) handles anything that is not a number, such as text.
 */
internal class LocalAddConst(@JvmField val slot: Int, private val d: Double, private val general: Expr) : Expr() {
    override fun eval(f: Frame): Any? {
        val v = f[slot]
        val r = if (v is Double) Nums.box(v + d) else general.eval(f)
        f[slot] = r
        return r
    }
}

/** `x = x + c` on a global variable; see [LocalAddConst]. */
internal class GlobalAddConst(@JvmField val slot: Int, private val d: Double, private val general: Expr) : Expr(), NeedsGlobals {
    @JvmField var g: Frame = EMPTY_ARGS
    override fun bind(g: Frame) {
        this.g = g
    }

    override fun eval(f: Frame): Any? {
        val g = g
        val v = g[slot]
        val r = if (v is Double) Nums.box(v + d) else general.eval(f)
        g[slot] = r
        return r
    }
}

/** `x++` / `x--` on a variable: yields the old value. */
internal class PostIncVar(private val get: Expr, private val makeSet: (Expr) -> Expr, private val delta: Double) : Expr() {
    private val holder = Holder()
    private val set: Expr = makeSet(holder)

    private class Holder : Expr() {
        @JvmField var v: Any? = null
        override fun eval(f: Frame): Any? = v
    }

    override fun eval(f: Frame): Any? {
        val old = get.eval(f)
        if (old !is Double) throw notNumber(old)
        // The holder is only read by the set node on the next line, on this same thread.
        holder.v = Nums.box(old + delta)
        set.eval(f)
        return old
    }
}

// ----- arithmetic -------------------------------------------------------------------------------

internal class Add(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    private val ln = l.isNum
    private val rn = r.isNum
    override val isNum: Boolean get() = ln && rn

    override fun eval(f: Frame): Any? {
        val a: Double
        val b: Double
        if (ln) a = l.evalD(f) else {
            val x = l.eval(f)
            if (x is Double) a = x else return Ops.addSlow(x, r.eval(f), this)
        }
        if (rn) b = r.evalD(f) else {
            val y = r.eval(f)
            if (y is Double) b = y else return Ops.addSlow(Nums.box(a), y, this)
        }
        return Nums.box(a + b)
    }

    override fun evalD(f: Frame): Double {
        val a: Double
        val b: Double
        if (ln) a = l.evalD(f) else {
            val x = l.eval(f)
            if (x is Double) a = x else return slowD(Ops.addSlow(x, r.eval(f), this))
        }
        if (rn) b = r.evalD(f) else {
            val y = r.eval(f)
            if (y is Double) b = y else return slowD(Ops.addSlow(Nums.box(a), y, this))
        }
        return a + b
    }

    private fun slowD(v: Any?): Double {
        if (v is Double) return v
        throw notNumber(v)
    }
}

internal class Sub(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    override val isNum: Boolean get() = true
    override fun evalD(f: Frame): Double = l.evalD(f) - r.evalD(f)
    override fun eval(f: Frame): Any? = Nums.box(l.evalD(f) - r.evalD(f))
}

internal class Mul(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    override val isNum: Boolean get() = true
    override fun evalD(f: Frame): Double = l.evalD(f) * r.evalD(f)
    override fun eval(f: Frame): Any? = Nums.box(l.evalD(f) * r.evalD(f))
}

internal class Div(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    override val isNum: Boolean get() = true
    override fun evalD(f: Frame): Double = l.evalD(f) / r.evalD(f)
    override fun eval(f: Frame): Any? = Nums.box(l.evalD(f) / r.evalD(f))
}

internal class Mod(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    override val isNum: Boolean get() = true
    override fun evalD(f: Frame): Double = l.evalD(f) % r.evalD(f)
    override fun eval(f: Frame): Any? = Nums.box(l.evalD(f) % r.evalD(f))
}

internal class Neg(@JvmField val e: Expr) : Expr() {
    override val isNum: Boolean get() = true
    override fun evalD(f: Frame): Double = -e.evalD(f)
    override fun eval(f: Frame): Any? = Nums.box(-e.evalD(f))
}

// ----- comparison -------------------------------------------------------------------------------

internal const val CMP_LT = 0
internal const val CMP_LE = 1
internal const val CMP_GT = 2
internal const val CMP_GE = 3

internal class Lt(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    private val ln = l.isNum
    private val rn = r.isNum
    override fun eval(f: Frame): Any? = Values.bool(evalB(f))
    override fun evalB(f: Frame): Boolean {
        val a: Double
        val b: Double
        if (ln) a = l.evalD(f) else {
            val x = l.eval(f)
            if (x is Double) a = x else return Ops.compareSlow(x, r.eval(f), this) < 0
        }
        if (rn) b = r.evalD(f) else {
            val y = r.eval(f)
            if (y is Double) b = y else return Ops.compareSlow(Nums.box(a), y, this) < 0
        }
        return a < b
    }
}

internal class Le(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    private val ln = l.isNum
    private val rn = r.isNum
    override fun eval(f: Frame): Any? = Values.bool(evalB(f))
    override fun evalB(f: Frame): Boolean {
        val a: Double
        val b: Double
        if (ln) a = l.evalD(f) else {
            val x = l.eval(f)
            if (x is Double) a = x else return Ops.compareSlow(x, r.eval(f), this) <= 0
        }
        if (rn) b = r.evalD(f) else {
            val y = r.eval(f)
            if (y is Double) b = y else return Ops.compareSlow(Nums.box(a), y, this) <= 0
        }
        return a <= b
    }
}

internal class Gt(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    private val ln = l.isNum
    private val rn = r.isNum
    override fun eval(f: Frame): Any? = Values.bool(evalB(f))
    override fun evalB(f: Frame): Boolean {
        val a: Double
        val b: Double
        if (ln) a = l.evalD(f) else {
            val x = l.eval(f)
            if (x is Double) a = x else return Ops.compareSlow(x, r.eval(f), this) > 0
        }
        if (rn) b = r.evalD(f) else {
            val y = r.eval(f)
            if (y is Double) b = y else return Ops.compareSlow(Nums.box(a), y, this) > 0
        }
        return a > b
    }
}

internal class Ge(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    private val ln = l.isNum
    private val rn = r.isNum
    override fun eval(f: Frame): Any? = Values.bool(evalB(f))
    override fun evalB(f: Frame): Boolean {
        val a: Double
        val b: Double
        if (ln) a = l.evalD(f) else {
            val x = l.eval(f)
            if (x is Double) a = x else return Ops.compareSlow(x, r.eval(f), this) >= 0
        }
        if (rn) b = r.evalD(f) else {
            val y = r.eval(f)
            if (y is Double) b = y else return Ops.compareSlow(Nums.box(a), y, this) >= 0
        }
        return a >= b
    }
}

internal class Eq(@JvmField val l: Expr, @JvmField val r: Expr, private val negate: Boolean) : Expr() {
    private val fast = l.isNum && r.isNum
    override fun eval(f: Frame): Any? = Values.bool(evalB(f))
    override fun evalB(f: Frame): Boolean {
        if (fast) return (l.evalD(f) == r.evalD(f)) != negate
        val a = l.eval(f)
        val b = r.eval(f)
        return Values.equal(a, b) != negate
    }
}

/** `x == 5` / `x != 5` with a literal number on the right. */
internal class EqConst(@JvmField val l: Expr, private val d: Double, private val negate: Boolean) : Expr() {
    private val ln = l.isNum
    override fun eval(f: Frame): Any? = Values.bool(evalB(f))
    override fun evalB(f: Frame): Boolean {
        if (ln) return (l.evalD(f) == d) != negate
        val a = l.eval(f)
        return (a is Double && a.toDouble() == d) != negate
    }
}

// ----- logic ------------------------------------------------------------------------------------

internal class And(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    override fun eval(f: Frame): Any? {
        val a = l.eval(f)
        if (!Values.truthy(a)) return a
        return r.eval(f)
    }

    override fun evalB(f: Frame): Boolean = l.evalB(f) && r.evalB(f)
}

internal class Or(@JvmField val l: Expr, @JvmField val r: Expr) : Expr() {
    override fun eval(f: Frame): Any? {
        val a = l.eval(f)
        if (Values.truthy(a)) return a
        return r.eval(f)
    }

    override fun evalB(f: Frame): Boolean = l.evalB(f) || r.evalB(f)
}

internal class Not(@JvmField val e: Expr) : Expr() {
    override fun eval(f: Frame): Any? = Values.bool(!e.evalB(f))
    override fun evalB(f: Frame): Boolean = !e.evalB(f)
}

internal class Ternary(@JvmField val c: Expr, @JvmField val a: Expr, @JvmField val b: Expr) : Expr() {
    override val isNum: Boolean get() = a.isNum && b.isNum
    override fun eval(f: Frame): Any? = if (c.evalB(f)) a.eval(f) else b.eval(f)
    override fun evalD(f: Frame): Double = if (c.evalB(f)) a.evalD(f) else b.evalD(f)
    override fun evalB(f: Frame): Boolean = if (c.evalB(f)) a.evalB(f) else b.evalB(f)
}

internal class Comma(@JvmField val a: Expr, @JvmField val b: Expr) : Expr() {
    override fun eval(f: Frame): Any? {
        a.eval(f)
        return b.eval(f)
    }
}

// ----- arrays, properties -----------------------------------------------------------------------

internal class ArrayLit(@JvmField val items: Array<Expr>) : Expr() {
    override fun eval(f: Frame): Any? {
        val a = ScriptArray(items.size)
        for (e in items) a.push(e.eval(f))
        return a
    }
}

internal class Index(@JvmField val obj: Expr, @JvmField val idx: Expr, private val rt: Interp) : Expr() {
    private var warned = false

    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        if (o is ScriptArray) {
            val i = idx.evalD(f).toInt()
            if (i >= 0 && i < o.size) return o.data[i]
            return outOfRange(i, o.size)
        }
        return slow(o, f)
    }

    override fun evalD(f: Frame): Double {
        val v = eval(f)
        if (v is Double) return v
        throw notNumber(v)
    }

    private fun outOfRange(i: Int, size: Int): Any? {
        if (!warned) {
            warned = true
            rt.warn("array index $i is outside 0..${size - 1}; the value read is null", pos)
        }
        return null
    }

    private fun slow(o: Any?, f: Frame): Any? {
        if (o is String) {
            val i = idx.evalD(f).toInt()
            return if (i >= 0 && i < o.length) Strings.charStr(o[i]) else null
        }
        if (o is ScriptMap) return o.map[Values.mapKey(idx.eval(f))]
        if (o == null) throw err("Cannot read an index of null")
        throw err("Cannot index a ${Values.typeName(o)}")
    }
}

internal class IndexSet(
    @JvmField val obj: Expr,
    @JvmField val idx: Expr,
    @JvmField val value: Expr,
) : Expr() {
    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        if (o is ScriptArray) {
            val i = idx.evalD(f).toInt()
            val v = value.eval(f)
            if (i >= 0 && i < o.size) {
                o.data[i] = v
                return v
            }
            if (i < 0) throw err("Array index $i is negative")
            if (i > 50_000_000) throw err("Array index $i is too large")
            o.setGrow(i, v)
            return v
        }
        if (o is ScriptMap) {
            val k = Values.mapKey(idx.eval(f))
            val v = value.eval(f)
            o.map[k] = v
            return v
        }
        if (o == null) throw err("Cannot assign to an index of null")
        throw err("Cannot assign to an index of a ${Values.typeName(o)}")
    }
}

/** `a[i] += x`, `a[i]++` and friends: the array and index are evaluated once. */
internal class IndexCompound(
    private val obj: Expr,
    private val idx: Expr,
    private val op: Int,
    private val rhs: Expr,
    private val postfix: Boolean,
) : Expr() {
    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        if (o is ScriptArray) {
            val i = idx.evalD(f).toInt()
            if (i < 0 || i >= o.size) throw err("Array index $i is outside 0..${o.size - 1}")
            val old = o.data[i]
            val nv = Ops.arith(op, old, rhs.eval(f), this)
            o.data[i] = nv
            return if (postfix) old else nv
        }
        if (o is ScriptMap) {
            val k = Values.mapKey(idx.eval(f))
            val old = o.map[k]
            val nv = Ops.arith(op, old, rhs.eval(f), this)
            o.map[k] = nv
            return if (postfix) old else nv
        }
        throw err("Cannot index a ${Values.typeName(o)}")
    }
}

internal class GetProp(@JvmField val obj: Expr, private val name: String, private val rt: Interp) : Expr() {
    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        try {
            return rt.getProp(o, name)
        } catch (e: ScriptError) {
            if (e.pos < 0) e.pos = pos
            throw e
        }
    }
}

internal class SetProp(
    @JvmField val obj: Expr,
    private val name: String,
    @JvmField val value: Expr,
    private val rt: Interp,
) : Expr() {
    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        val v = value.eval(f)
        try {
            rt.setProp(o, name, v)
        } catch (e: ScriptError) {
            if (e.pos < 0) e.pos = pos
            throw e
        }
        return v
    }
}

internal class PropCompound(
    private val obj: Expr,
    private val name: String,
    private val op: Int,
    private val rhs: Expr,
    private val postfix: Boolean,
    private val rt: Interp,
) : Expr() {
    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        try {
            val old = rt.getProp(o, name)
            val nv = Ops.arith(op, old, rhs.eval(f), this)
            rt.setProp(o, name, nv)
            return if (postfix) old else nv
        } catch (e: ScriptError) {
            if (e.pos < 0) e.pos = pos
            throw e
        }
    }
}

// ----- calls ------------------------------------------------------------------------------------

internal class Call(
    @JvmField val callee: Expr,
    @JvmField val args: Array<Expr>,
    private val rt: Interp,
    private val label: String?,
) : Expr() {
    override fun eval(f: Frame): Any? {
        val c = callee.eval(f)
        if (c is ScriptFunction) {
            val p = c.proto
            val nf = arrayOfNulls<Any?>(p.frameSize)
            nf[SLOT_PARENT] = c.closure
            nf[SLOT_THIS] = c.self
            val a = args
            val np = p.nParams
            val n = if (a.size < np) a.size else np
            var i = 0
            while (i < n) {
                nf[SLOT_FIRST + i] = a[i].eval(f)
                i++
            }
            while (i < a.size) {
                a[i].eval(f)
                i++
            }
            if (n < np) p.applyDefaults(nf, n)
            try {
                p.body.exec(nf)
            } catch (e: ScriptError) {
                e.addTrace(p.name, pos)
                throw e
            } catch (e: StackOverflowError) {
                throw ScriptError("Too much recursion in '${p.name}' (stack overflow)", pos)
            }
            return nf[SLOT_RETURN]
        }
        return callOther(c, f)
    }

    private fun callOther(c: Any?, f: Frame): Any? {
        if (c !is Callable) {
            val what = label?.let { "'$it'" } ?: "This value"
            throw err("$what is ${if (c == null) "null" else "a ${Values.typeName(c)}"}, not a function")
        }
        val n = args.size
        val argv: Array<Any?>
        if (n == 0) argv = EMPTY_ARGS else {
            argv = arrayOfNulls(n)
            for (i in 0 until n) argv[i] = args[i].eval(f)
        }
        try {
            return c.call(rt, argv)
        } catch (e: StopSignal) {
            throw e
        } catch (e: ScriptError) {
            if (e.pos < 0) e.pos = pos else if (c is ScriptClass || c is ScriptFunction) e.addTrace(label ?: "call", pos)
            throw e
        } catch (e: StackOverflowError) {
            throw ScriptError("Too much recursion (stack overflow)", pos)
        } catch (e: RuntimeException) {
            throw ScriptError("${label ?: "call"}: ${Interp.describe(e)}", pos)
        }
    }
}

internal class MethodCall(
    @JvmField val obj: Expr,
    private val name: String,
    @JvmField val args: Array<Expr>,
    private val rt: Interp,
) : Expr() {
    /** `red()` / `green()` / `blue()` / `alpha()` run once per pixel, so they skip the generic path. */
    private val colorOp: Int = if (args.isNotEmpty()) 0 else when (name) {
        "red" -> 1
        "green" -> 2
        "blue" -> 3
        "alpha" -> 4
        else -> 0
    }

    override fun eval(f: Frame): Any? {
        val o = obj.eval(f)
        if (colorOp != 0 && o is ColorValue) return Nums.box(channel(o.argb))
        return slow(o, f)
    }

    override fun evalD(f: Frame): Double {
        val o = obj.eval(f)
        if (colorOp != 0 && o is ColorValue) return channel(o.argb).toDouble()
        val v = slow(o, f)
        if (v is Double) return v
        throw notNumber(v)
    }

    private fun channel(c: Int): Int = when (colorOp) {
        1 -> (c shr 16) and 0xFF
        2 -> (c shr 8) and 0xFF
        3 -> c and 0xFF
        else -> c ushr 24
    }

    private fun slow(o: Any?, f: Frame): Any? {
        val n = args.size
        val argv: Array<Any?>
        if (n == 0) argv = EMPTY_ARGS else {
            argv = arrayOfNulls(n)
            for (i in 0 until n) argv[i] = args[i].eval(f)
        }
        try {
            return rt.invokeMethod(o, name, argv)
        } catch (e: StopSignal) {
            throw e
        } catch (e: ScriptError) {
            if (e.pos < 0) e.pos = pos else if (o is ScriptInstance || o is ScriptClass) e.addTrace(name, pos)
            throw e
        } catch (e: StackOverflowError) {
            throw ScriptError("Too much recursion (stack overflow)", pos)
        } catch (e: RuntimeException) {
            throw ScriptError("$name(): ${Interp.describe(e)}", pos)
        }
    }
}

/** Creates a function value that remembers the frame it was created in. */
internal class MakeFn(private val proto: FnProto) : Expr() {
    override fun eval(f: Frame): Any? = ScriptFunction(proto, f, f[SLOT_THIS])
}

// ----- statements -------------------------------------------------------------------------------

internal class ExprStmt(@JvmField val e: Expr) : Stmt() {
    override fun exec(f: Frame): Int {
        e.eval(f)
        return C_NORMAL
    }
}

internal class Block(@JvmField val body: Array<Stmt>) : Stmt() {
    override fun exec(f: Frame): Int {
        val b = body
        var i = 0
        val n = b.size
        while (i < n) {
            val r = b[i].exec(f)
            if (r != C_NORMAL) return r
            i++
        }
        return C_NORMAL
    }
}

internal class If(@JvmField val c: Expr, @JvmField val t: Stmt, @JvmField val e: Stmt?) : Stmt() {
    override fun exec(f: Frame): Int {
        if (c.evalB(f)) return t.exec(f)
        val e = e ?: return C_NORMAL
        return e.exec(f)
    }
}

internal class While(@JvmField val c: Expr, @JvmField val body: Stmt, private val ctl: Control) : Stmt() {
    override fun exec(f: Frame): Int {
        val ctl = ctl
        while (true) {
            if (ctl.stop) throw StopSignal()
            if (!c.evalB(f)) return C_NORMAL
            val r = body.exec(f)
            if (r != C_NORMAL) {
                if (r == C_BREAK) return C_NORMAL
                if (r == C_RETURN) return C_RETURN
            }
        }
    }
}

internal class DoWhile(@JvmField val body: Stmt, @JvmField val c: Expr, private val ctl: Control) : Stmt() {
    override fun exec(f: Frame): Int {
        val ctl = ctl
        while (true) {
            if (ctl.stop) throw StopSignal()
            val r = body.exec(f)
            if (r != C_NORMAL) {
                if (r == C_BREAK) return C_NORMAL
                if (r == C_RETURN) return C_RETURN
            }
            if (!c.evalB(f)) return C_NORMAL
        }
    }
}

internal class For(
    private val init: Stmt?,
    private val cond: Expr?,
    private val incr: Expr?,
    private val body: Stmt,
    private val ctl: Control,
) : Stmt() {
    override fun exec(f: Frame): Int {
        val ctl = ctl
        init?.exec(f)
        while (true) {
            if (ctl.stop) throw StopSignal()
            if (cond != null && !cond.evalB(f)) return C_NORMAL
            val r = body.exec(f)
            if (r != C_NORMAL) {
                if (r == C_BREAK) return C_NORMAL
                if (r == C_RETURN) return C_RETURN
            }
            incr?.eval(f)
        }
    }
}

internal class ForEach(
    private val assign: (Frame, Any?) -> Unit,
    private val iter: Expr,
    private val body: Stmt,
    private val ctl: Control,
) : Stmt() {
    override fun exec(f: Frame): Int {
        val ctl = ctl
        val it = iter.eval(f)
        if (it is ScriptArray) {
            var i = 0
            while (i < it.size) {
                if (ctl.stop) throw StopSignal()
                assign(f, it.data[i])
                val r = body.exec(f)
                if (r == C_BREAK) return C_NORMAL
                if (r == C_RETURN) return C_RETURN
                i++
            }
            return C_NORMAL
        }
        if (it is String) {
            for (ch in it) {
                if (ctl.stop) throw StopSignal()
                assign(f, Strings.charStr(ch))
                val r = body.exec(f)
                if (r == C_BREAK) return C_NORMAL
                if (r == C_RETURN) return C_RETURN
            }
            return C_NORMAL
        }
        if (it is ScriptMap) {
            for (k in ArrayList(it.map.keys)) {
                if (ctl.stop) throw StopSignal()
                assign(f, k)
                val r = body.exec(f)
                if (r == C_BREAK) return C_NORMAL
                if (r == C_RETURN) return C_RETURN
            }
            return C_NORMAL
        }
        throw ScriptError("Cannot loop over ${Values.typeName(it)}; expected an array", iter.pos)
    }
}

internal class Return(@JvmField val e: Expr?) : Stmt() {
    override fun exec(f: Frame): Int {
        f[SLOT_RETURN] = e?.eval(f)
        return C_RETURN
    }
}

internal object Break : Stmt() {
    override fun exec(f: Frame): Int = C_BREAK
}

internal object Continue : Stmt() {
    override fun exec(f: Frame): Int = C_CONTINUE
}

internal class Print(private val e: Expr, private val rt: Interp) : Stmt() {
    override fun exec(f: Frame): Int {
        rt.host.log(Values.str(e.eval(f)))
        return C_NORMAL
    }
}

/** Builds a class value at run time and stores it in its variable. */
internal class ClassInit(
    private val name: String,
    private val superExpr: Expr?,
    private val methods: Array<FnProto>,
    private val staticMethods: Array<FnProto>,
    private val staticFieldNames: Array<String>,
    private val staticFieldInits: Array<Expr?>,
    private val fieldInit: FnProto?,
    private val store: (Frame, Any?) -> Unit,
) : Stmt() {
    override fun exec(f: Frame): Int {
        var sup: ScriptClass? = null
        if (superExpr != null) {
            val s = superExpr.eval(f)
            sup = s as? ScriptClass ?: throw ScriptError("Class $name can only extend another script class", pos)
        }
        val cls = ScriptClass(name, sup)
        for (m in methods) cls.methods[m.name] = ScriptFunction(m, f, null)
        for (m in staticMethods) cls.statics[m.name] = ScriptFunction(m, f, null)
        if (fieldInit != null) cls.fieldInit = ScriptFunction(fieldInit, f, null)
        store(f, cls)
        for (i in staticFieldNames.indices) cls.statics[staticFieldNames[i]] = staticFieldInits[i]?.eval(f)
        return C_NORMAL
    }
}
