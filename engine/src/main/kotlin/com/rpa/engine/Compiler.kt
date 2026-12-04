package com.rpa.engine

/** A script that parsed and resolved cleanly and is ready to run once. */
class Program internal constructor(
    internal val body: Stmt,
    internal val globals: Frame,
    val source: String,
)

/** Writes a value into a resolved variable slot (used by for-each, function and class declarations). */
internal class Store(private val kind: Int, private val depth: Int, private val slot: Int) :
    (Frame, Any?) -> Unit, NeedsGlobals {
    private var g: Frame = EMPTY_ARGS

    override fun bind(g: Frame) {
        this.g = g
    }

    override fun invoke(f: Frame, v: Any?) {
        when (kind) {
            KIND_LOCAL -> f[slot] = v
            KIND_GLOBAL -> g[slot] = v
            else -> {
                var p = f
                var d = depth
                while (d > 0) {
                    @Suppress("UNCHECKED_CAST")
                    p = p[SLOT_PARENT] as Frame
                    d--
                }
                p[slot] = v
            }
        }
    }
}

private const val KIND_LOCAL = 0
private const val KIND_GLOBAL = 1
private const val KIND_UP = 2

/**
 * Turns the syntax tree into runnable nodes, resolving every variable to a frame slot up front so
 * running code never looks names up.
 */
internal class Compiler(
    private val rt: Interp,
    private val builtins: Map<String, Any?>,
    private val unsupported: Set<String>,
) {
    private class FnCtx(val parent: FnCtx?) {
        val scopes = ArrayList<HashMap<String, Int>>()
        var next = SLOT_FIRST
        var loops = 0

        fun lookup(name: String): Int {
            for (i in scopes.size - 1 downTo 0) {
                val s = scopes[i][name]
                if (s != null) return s
            }
            return -1
        }

        fun declare(name: String): Int {
            val top = scopes[scopes.size - 1]
            val existing = top[name]
            if (existing != null) return existing
            val slot = next++
            top[name] = slot
            return slot
        }

        fun push() {
            scopes.add(HashMap())
        }

        fun pop() {
            scopes.removeAt(scopes.size - 1)
        }
    }

    private var cur = FnCtx(null)
    private val globalNodes = ArrayList<NeedsGlobals>()
    private val ctl = rt.ctl

    fun compile(program: List<St>, source: String): Program {
        cur = FnCtx(null)
        cur.push()
        // Top-level names are visible to every function, wherever in the script they are declared.
        for (s in program) {
            when (s) {
                is SVar -> for (n in s.names) cur.declare(n)
                is SFun -> cur.declare(s.fn.name!!)
                is SClass -> cur.declare(s.cls.name)
                else -> {}
            }
        }
        val body = block(program)
        val globals = arrayOfNulls<Any?>(cur.next)
        for (n in globalNodes) n.bind(globals)
        return Program(body, globals, source)
    }

    // ----- variables ----------------------------------------------------------------------------

    private class Loc(val kind: Int, val depth: Int, val slot: Int)

    private fun find(name: String): Loc? {
        var ctx: FnCtx? = cur
        var depth = 0
        while (ctx != null) {
            val slot = ctx.lookup(name)
            if (slot >= 0) {
                return when {
                    ctx.parent == null -> Loc(KIND_GLOBAL, 0, slot)
                    depth == 0 -> Loc(KIND_LOCAL, 0, slot)
                    else -> Loc(KIND_UP, depth, slot)
                }
            }
            ctx = ctx.parent
            depth++
        }
        return null
    }

    private fun getVar(name: String): Expr {
        val loc = find(name)
        if (loc == null) {
            if (builtins.containsKey(name)) return Const(builtins[name])
            if (name in unsupported) return Unsupported(name)
            return Undefined(name)
        }
        return when (loc.kind) {
            KIND_LOCAL -> LocalGet(loc.slot)
            KIND_GLOBAL -> GlobalGet(loc.slot).also { globalNodes.add(it) }
            else -> UpGet(loc.depth, loc.slot)
        }
    }

    private fun setVar(name: String, value: Expr): Expr? {
        val loc = find(name) ?: return null
        // `x = x + 1` (how most loops count) gets a node of its own: it is run more than anything else.
        if (value is Add && value.r is NumConst) {
            val l = value.l
            if (loc.kind == KIND_LOCAL && l is LocalGet && l.slot == loc.slot) {
                return LocalAddConst(loc.slot, (value.r as NumConst).d, value)
            }
            if (loc.kind == KIND_GLOBAL && l is GlobalGet && l.slot == loc.slot) {
                return GlobalAddConst(loc.slot, (value.r as NumConst).d, value).also { globalNodes.add(it) }
            }
        }
        return when (loc.kind) {
            KIND_LOCAL -> LocalSet(loc.slot, value)
            KIND_GLOBAL -> GlobalSet(loc.slot, value).also { globalNodes.add(it) }
            else -> UpSet(loc.depth, loc.slot, value)
        }
    }

    private fun storeFor(name: String): Store {
        val loc = find(name)!!
        val s = Store(loc.kind, loc.depth, loc.slot)
        if (loc.kind == KIND_GLOBAL) globalNodes.add(s)
        return s
    }

    // ----- statements ---------------------------------------------------------------------------

    /**
     * Compiles a statement list in the current scope. Functions declared in the block are created
     * before its other statements run, so they can be called from anywhere in the block and can
     * call each other; their bodies still see only the variables declared above them.
     */
    private fun block(stmts: List<St>): Stmt {
        for (s in stmts) if (s is SFun) cur.declare(s.fn.name!!)
        val inits = ArrayList<Stmt>()
        val rest = ArrayList<Stmt>(stmts.size)
        for (s in stmts) {
            if (s is SFun) {
                val set = setVar(s.fn.name!!, MakeFn(fn(s.fn)).also { it.pos = s.pos })!!
                inits.add(ExprStmt(set).also { it.pos = s.pos })
            } else {
                rest.add(stmt(s))
            }
        }
        val out = inits
        out.addAll(rest)
        return when (out.size) {
            0 -> Nop
            1 -> out[0]
            else -> Block(out.toTypedArray())
        }
    }

    /** A loop or branch body: braces open a new scope, a bare statement does not. */
    private fun scoped(s: St): Stmt = stmt(s)

    private fun stmt(s: St): Stmt {
        val n: Stmt = when (s) {
            is SExpr -> ExprStmt(expr(s.e))
            is SVar -> varDecl(s)
            is SBlock -> {
                cur.push()
                val b = block(s.body)
                cur.pop()
                b
            }
            is SIf -> If(expr(s.c), scoped(s.t), s.e?.let { scoped(it) })
            is SWhile -> {
                val c = expr(s.c)
                cur.loops++
                val body = scoped(s.body)
                cur.loops--
                While(c, body, ctl)
            }
            is SDoWhile -> {
                cur.loops++
                val body = scoped(s.body)
                cur.loops--
                DoWhile(body, expr(s.c), ctl)
            }
            is SFor -> {
                cur.push()
                val init = s.init?.let { stmt(it) }
                val cond = s.cond?.let { expr(it) }
                val incr = s.incr?.let { expr(it) }
                cur.loops++
                val body = scoped(s.body)
                cur.loops--
                cur.pop()
                For(init, cond, incr, body, ctl)
            }
            is SForEach -> {
                val iter = expr(s.iter)
                cur.push()
                cur.declare(s.name)
                val store = storeFor(s.name)
                cur.loops++
                val body = scoped(s.body)
                cur.loops--
                cur.pop()
                ForEach(store, iter, body, ctl)
            }
            is SReturn -> Return(s.e?.let { expr(it) })
            is SBreak -> {
                if (cur.loops == 0) throw ScriptError("'break' can only be used inside a loop", s.pos)
                Break
            }
            is SContinue -> {
                if (cur.loops == 0) throw ScriptError("'continue' can only be used inside a loop", s.pos)
                Continue
            }
            is SFun -> {
                cur.declare(s.fn.name!!)
                ExprStmt(setVar(s.fn.name, MakeFn(fn(s.fn)))!!)
            }
            is SClass -> classDecl(s)
            is SPrint -> Print(expr(s.e), rt)
        }
        if (n !== Nop && n !== Break && n !== Continue && n.pos < 0) n.pos = s.pos
        return n
    }

    private fun varDecl(s: SVar): Stmt {
        val out = ArrayList<Stmt>(s.names.size)
        for (i in s.names.indices) {
            // The initialiser is compiled before the name is declared, so `var a = a` sees the outer a.
            val init: Expr = s.inits[i]?.let { expr(it) } ?: Const(null)
            cur.declare(s.names[i])
            val set = setVar(s.names[i], init)!!
            set.pos = s.pos
            out.add(ExprStmt(set).also { it.pos = s.pos })
        }
        return if (out.size == 1) out[0] else Block(out.toTypedArray())
    }

    private fun fn(decl: FnDecl): FnProto {
        val proto = FnProto(decl.name ?: "<lambda>", decl.params.size, decl.pos)
        val ctx = FnCtx(cur)
        ctx.push()
        val saved = cur
        cur = ctx
        try {
            for (p in decl.params) {
                val slot = ctx.next++
                ctx.scopes[0][p] = slot
            }
            if (decl.defaults.any { it != null }) {
                proto.defaults = Array(decl.params.size) { i -> decl.defaults[i]?.let { expr(it) } }
            }
            ctx.push()
            proto.body = block(decl.body)
            proto.frameSize = ctx.next
        } finally {
            cur = saved
        }
        return proto
    }

    private fun classDecl(s: SClass): Stmt {
        val d = s.cls
        cur.declare(d.name)
        val superExpr = d.superName?.let { getVar(it).also { e -> e.pos = d.pos } }
        val methods = d.methods.map { fn(it) }.toTypedArray()
        val statics = d.staticMethods.map { fn(it) }.toTypedArray()
        val fieldInit = if (d.fields.isEmpty()) null else {
            val body = d.fields.map { (name, init) ->
                SExpr(EAssign(EProp(EThis(), name), null, init ?: ENull()).also { it.pos = d.pos }) as St
            }
            fn(FnDecl("<fields>", emptyList(), emptyList(), body, d.pos))
        }
        val staticNames = d.staticFields.map { it.first }.toTypedArray()
        val staticInits: Array<Expr?> = d.staticFields.map { it.second?.let { e -> expr(e) } }.toTypedArray()
        return ClassInit(d.name, superExpr, methods, statics, staticNames, staticInits, fieldInit, storeFor(d.name))
    }

    // ----- expressions --------------------------------------------------------------------------

    private fun exprs(list: List<Ex>): Array<Expr> = Array(list.size) { expr(list[it]) }

    private fun expr(e: Ex): Expr {
        val n: Expr = when (e) {
            is ENum -> NumConst(e.v)
            is EStr -> Const(e.v)
            is EBool -> Const(Values.bool(e.v))
            is ENull -> Const(null)
            is EThis -> LocalGet(SLOT_THIS)
            is EVar -> getVar(e.name)
            is EAssign -> assign(e)
            is EIncDec -> incDec(e)
            is EBin -> binary(e)
            is ELogic -> if (e.isAnd) And(expr(e.l), expr(e.r)) else Or(expr(e.l), expr(e.r))
            is EUn -> if (e.op == T.BANG) Not(expr(e.e)) else Neg(expr(e.e))
            is ETern -> Ternary(expr(e.c), expr(e.a), expr(e.b))
            is ECall -> {
                val callee = e.callee
                if (callee is EProp) {
                    MethodCall(expr(callee.obj), callee.name, exprs(e.args), rt)
                } else {
                    Call(expr(callee), exprs(e.args), rt, (callee as? EVar)?.name)
                }
            }
            is EIndex -> Index(expr(e.obj), expr(e.idx), rt)
            is EProp -> GetProp(expr(e.obj), e.name, rt)
            is EArr -> ArrayLit(exprs(e.items))
            is EFn -> {
                val name = e.fn.name
                if (name != null) {
                    // A named function expression can call itself by name.
                    cur.push()
                    cur.declare(name)
                    val made = setVar(name, MakeFn(fn(e.fn)))!!
                    cur.pop()
                    made
                } else MakeFn(fn(e.fn))
            }
            is ECommaPair -> Comma(expr(e.first), expr(e.second))
        }
        if (n.pos < 0) n.pos = e.pos
        return n
    }

    private fun opCode(t: T): Int = when (t) {
        T.PLUS -> OP_ADD
        T.MINUS -> OP_SUB
        T.STAR -> OP_MUL
        T.SLASH -> OP_DIV
        else -> OP_MOD
    }

    private fun arith(op: T, l: Expr, r: Expr): Expr = when (op) {
        T.PLUS -> Add(l, r)
        T.MINUS -> Sub(l, r)
        T.STAR -> Mul(l, r)
        T.SLASH -> Div(l, r)
        else -> Mod(l, r)
    }

    private fun binary(e: EBin): Expr {
        val l = expr(e.l)
        val r = expr(e.r)
        return when (e.op) {
            T.PLUS, T.MINUS, T.STAR, T.SLASH, T.PERCENT -> arith(e.op, l, r)
            T.LT -> Lt(l, r)
            T.LE -> Le(l, r)
            T.GT -> Gt(l, r)
            T.GE -> Ge(l, r)
            T.EQ -> if (r is NumConst) EqConst(l, r.d, false) else Eq(l, r, false)
            T.NE -> if (r is NumConst) EqConst(l, r.d, true) else Eq(l, r, true)
            else -> throw ScriptError("Unsupported operator", e.pos)
        }
    }

    private fun assign(e: EAssign): Expr {
        when (val target = e.target) {
            is EVar -> {
                val value = if (e.op == null) expr(e.value) else {
                    arith(e.op, getVar(target.name).also { it.pos = target.pos }, expr(e.value)).also { it.pos = e.pos }
                }
                return setVar(target.name, value) ?: Undefined(target.name)
            }
            is EIndex -> {
                val obj = expr(target.obj)
                val idx = expr(target.idx)
                return if (e.op == null) IndexSet(obj, idx, expr(e.value)).also { it.pos = target.pos }
                else IndexCompound(obj, idx, opCode(e.op), expr(e.value), false).also { it.pos = target.pos }
            }
            is EProp -> {
                val obj = expr(target.obj)
                return if (e.op == null) SetProp(obj, target.name, expr(e.value), rt).also { it.pos = target.pos }
                else PropCompound(obj, target.name, opCode(e.op), expr(e.value), false, rt).also { it.pos = target.pos }
            }
            else -> throw ScriptError("Invalid assignment target", e.pos)
        }
    }

    private fun incDec(e: EIncDec): Expr {
        when (val target = e.target) {
            is EVar -> {
                if (find(target.name) == null) return Undefined(target.name)
                val get = getVar(target.name).also { it.pos = target.pos }
                if (e.prefix) {
                    return setVar(target.name, Add(get, NumConst(e.delta)).also { it.pos = e.pos })!!
                }
                return PostIncVar(get, { v -> setVar(target.name, v)!! }, e.delta)
            }
            is EIndex -> return IndexCompound(
                expr(target.obj), expr(target.idx), OP_ADD, NumConst(e.delta), !e.prefix
            ).also { it.pos = target.pos }
            is EProp -> return PropCompound(
                expr(target.obj), target.name, OP_ADD, NumConst(e.delta), !e.prefix, rt
            ).also { it.pos = target.pos }
            else -> throw ScriptError("Invalid target for ++/--", e.pos)
        }
    }
}
