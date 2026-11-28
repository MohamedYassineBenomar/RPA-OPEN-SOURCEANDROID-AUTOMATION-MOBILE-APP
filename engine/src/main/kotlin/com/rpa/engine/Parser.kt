package com.rpa.engine

// ---------------------------------------------------------------------------------------------
// Syntax tree. The parser produces it; the compiler turns it into runnable nodes.
// ---------------------------------------------------------------------------------------------

internal sealed class Ex {
    @JvmField var pos: Int = -1
}

internal class ENum(val v: Double) : Ex()
internal class EStr(val v: String) : Ex()
internal class EBool(val v: Boolean) : Ex()
internal class ENull : Ex()
internal class EThis : Ex()
internal class EVar(val name: String) : Ex()

/** [op] is null for plain `=`, otherwise the arithmetic token of a compound assignment. */
internal class EAssign(val target: Ex, val op: T?, val value: Ex) : Ex()
internal class EIncDec(val target: Ex, val delta: Double, val prefix: Boolean) : Ex()
internal class EBin(val op: T, val l: Ex, val r: Ex) : Ex()
internal class ELogic(val isAnd: Boolean, val l: Ex, val r: Ex) : Ex()
internal class EUn(val op: T, val e: Ex) : Ex()
internal class ETern(val c: Ex, val a: Ex, val b: Ex) : Ex()
internal class ECall(val callee: Ex, val args: List<Ex>) : Ex()
internal class EIndex(val obj: Ex, val idx: Ex) : Ex()
internal class EProp(val obj: Ex, val name: String) : Ex()
internal class EArr(val items: List<Ex>) : Ex()
internal class EFn(val fn: FnDecl) : Ex()

internal sealed class St {
    @JvmField var pos: Int = -1
}

internal class SExpr(val e: Ex) : St()
internal class SVar(val names: List<String>, val inits: List<Ex?>) : St()
internal class SBlock(val body: List<St>) : St()
internal class SIf(val c: Ex, val t: St, val e: St?) : St()
internal class SWhile(val c: Ex, val body: St) : St()
internal class SDoWhile(val body: St, val c: Ex) : St()
internal class SFor(val init: St?, val cond: Ex?, val incr: Ex?, val body: St) : St()
internal class SForEach(val name: String, val iter: Ex, val body: St) : St()
internal class SReturn(val e: Ex?) : St()
internal class SBreak : St()
internal class SContinue : St()
internal class SFun(val fn: FnDecl) : St()
internal class SClass(val cls: ClassDecl) : St()
internal class SPrint(val e: Ex) : St()

internal class FnDecl(
    val name: String?,
    val params: List<String>,
    val defaults: List<Ex?>,
    val body: List<St>,
    val pos: Int,
)

internal class ClassDecl(
    val name: String,
    val superName: String?,
    val methods: List<FnDecl>,
    val staticMethods: List<FnDecl>,
    val fields: List<Pair<String, Ex?>>,
    val staticFields: List<Pair<String, Ex?>>,
    val pos: Int,
)

// ---------------------------------------------------------------------------------------------
// Recursive-descent parser.
// ---------------------------------------------------------------------------------------------

internal class Parser(private val toks: ArrayList<Token>) {
    private var p = 0

    private fun peek() = toks[p]
    private fun peekType() = toks[p].type
    private fun at(t: T) = toks[p].type == t
    private fun advance() = toks[p++]

    private fun match(t: T): Boolean {
        if (toks[p].type == t) {
            p++
            return true
        }
        return false
    }

    private fun expect(t: T, what: String): Token {
        if (toks[p].type == t) return toks[p++]
        throw fail("Expected $what")
    }

    private fun fail(msg: String): ScriptError {
        val t = toks[p]
        val found = when (t.type) {
            T.EOF -> "end of script"
            T.NUM, T.STR, T.ID -> "'${t.text.take(20)}'"
            else -> if (t.text.isNotEmpty()) "'${t.text}'" else describe(t.type)
        }
        return ScriptError("$msg but found $found", t.pos)
    }

    private fun describe(t: T): String = when (t) {
        T.LP -> "'('"; T.RP -> "')'"; T.LB -> "'{'"; T.RB -> "'}'"; T.LK -> "'['"; T.RK -> "']'"
        T.COMMA -> "','"; T.SEMI -> "';'"; T.DOT -> "'.'"; T.COLON -> "':'"; T.QUESTION -> "'?'"
        T.PLUS -> "'+'"; T.MINUS -> "'-'"; T.STAR -> "'*'"; T.SLASH -> "'/'"; T.PERCENT -> "'%'"
        T.BANG -> "'!'"; T.ASSIGN -> "'='"; T.EQ -> "'=='"; T.NE -> "'!='"; T.LT -> "'<'"; T.LE -> "'<='"
        T.GT -> "'>'"; T.GE -> "'>='"; T.ARROW -> "'=>'"; T.INC -> "'++'"; T.DEC -> "'--'"
        else -> t.name.lowercase()
    }

    fun parseProgram(): List<St> {
        val out = ArrayList<St>()
        while (!at(T.EOF)) out.add(declaration())
        return out
    }

    /** A statement ends at `;`, or leniently before `}`, at end of script, or at a line break. */
    private fun endStatement() {
        if (match(T.SEMI)) return
        if (at(T.RB) || at(T.EOF) || peek().nlBefore) return
        throw fail("Expected ';'")
    }

    private fun declaration(): St {
        val start = peek().pos
        val s: St = when (peekType()) {
            T.FUN -> if (toks[p + 1].type == T.ID) {
                advance()
                SFun(function(advance().text, start))
            } else statement()
            T.VAR -> varDecl()
            T.CLASS -> classDecl()
            else -> statement()
        }
        if (s.pos < 0) s.pos = start
        return s
    }

    private fun varDecl(): St {
        expect(T.VAR, "'var'")
        val names = ArrayList<String>(1)
        val inits = ArrayList<Ex?>(1)
        do {
            names.add(expect(T.ID, "a variable name").text)
            inits.add(if (match(T.ASSIGN)) expression() else null)
        } while (match(T.COMMA))
        endStatement()
        return SVar(names, inits)
    }

    private fun params(): Pair<List<String>, List<Ex?>> {
        val names = ArrayList<String>(4)
        val defaults = ArrayList<Ex?>(4)
        expect(T.LP, "'('")
        if (!at(T.RP)) {
            do {
                match(T.VAR)
                names.add(expect(T.ID, "a parameter name").text)
                defaults.add(if (match(T.ASSIGN)) ternary() else null)
            } while (match(T.COMMA))
        }
        expect(T.RP, "')'")
        return Pair(names, defaults)
    }

    private fun function(name: String?, pos: Int): FnDecl {
        val (names, defaults) = params()
        expect(T.LB, "'{' to start the function body")
        return FnDecl(name, names, defaults, blockBody(), pos)
    }

    private fun blockBody(): List<St> {
        val out = ArrayList<St>()
        while (!at(T.RB)) {
            if (at(T.EOF)) throw fail("Expected '}'")
            out.add(declaration())
        }
        advance()
        return out
    }

    private fun classDecl(): St {
        val start = advance().pos
        val name = expect(T.ID, "a class name").text
        var superName: String? = null
        if (match(T.LT) || match(T.COLON) || (at(T.ID) && peek().text == "extends" && advance() != null)) {
            superName = expect(T.ID, "a parent class name").text
        }
        expect(T.LB, "'{'")
        val methods = ArrayList<FnDecl>()
        val statics = ArrayList<FnDecl>()
        val fields = ArrayList<Pair<String, Ex?>>()
        val staticFields = ArrayList<Pair<String, Ex?>>()
        while (!match(T.RB)) {
            if (at(T.EOF)) throw fail("Expected '}' to close class $name")
            if (match(T.SEMI)) continue
            val isStatic = match(T.STATIC)
            if (match(T.VAR)) {
                do {
                    val fname = expect(T.ID, "a field name").text
                    val init = if (match(T.ASSIGN)) expression() else null
                    (if (isStatic) staticFields else fields).add(Pair(fname, init))
                } while (match(T.COMMA))
                endStatement()
                continue
            }
            match(T.FUN)
            val mpos = peek().pos
            val mname = expect(T.ID, "a method name").text
            if (at(T.ASSIGN) || at(T.SEMI)) {
                val init = if (match(T.ASSIGN)) expression() else null
                (if (isStatic) staticFields else fields).add(Pair(mname, init))
                endStatement()
                continue
            }
            (if (isStatic) statics else methods).add(function(mname, mpos))
        }
        return SClass(ClassDecl(name, superName, methods, statics, fields, staticFields, start))
    }

    private fun statement(): St {
        val start = peek().pos
        val s: St = when (peekType()) {
            T.LB -> {
                advance()
                SBlock(blockBody())
            }
            T.IF -> {
                advance()
                expect(T.LP, "'(' after 'if'")
                val c = expression()
                expect(T.RP, "')'")
                val t = statement()
                val e = if (match(T.ELSE)) statement() else null
                SIf(c, t, e)
            }
            T.WHILE -> {
                advance()
                expect(T.LP, "'(' after 'while'")
                val c = expression()
                expect(T.RP, "')'")
                SWhile(c, statement())
            }
            T.DO -> {
                advance()
                val body = statement()
                expect(T.WHILE, "'while' after the do-block")
                expect(T.LP, "'('")
                val c = expression()
                expect(T.RP, "')'")
                endStatement()
                SDoWhile(body, c)
            }
            T.FOR -> forStatement()
            T.RETURN -> {
                advance()
                val e = if (at(T.SEMI) || at(T.RB) || at(T.EOF)) null else expression()
                endStatement()
                SReturn(e)
            }
            T.BREAK -> {
                advance()
                endStatement()
                SBreak()
            }
            T.CONTINUE -> {
                advance()
                endStatement()
                SContinue()
            }
            T.SEMI -> {
                advance()
                SBlock(emptyList())
            }
            T.VAR -> varDecl()
            T.FUN -> if (toks[p + 1].type == T.ID) {
                advance()
                SFun(function(advance().text, start))
            } else exprStatement()
            T.CLASS -> classDecl()
            T.ID -> if (peek().text == "print" && toks[p + 1].type != T.LP && toks[p + 1].type != T.ASSIGN &&
                toks[p + 1].type != T.DOT && toks[p + 1].type != T.SEMI
            ) {
                advance()
                val e = expression()
                endStatement()
                SPrint(e)
            } else exprStatement()
            else -> exprStatement()
        }
        if (s.pos < 0) s.pos = start
        return s
    }

    private fun exprStatement(): St {
        val e = expression()
        endStatement()
        return SExpr(e)
    }

    private fun forStatement(): St {
        advance()
        expect(T.LP, "'(' after 'for'")
        // for (var item : array)  /  for (item : array)  /  for (var item in array)
        val save = p
        match(T.VAR)
        if (at(T.ID)) {
            val name = advance().text
            if (match(T.COLON) || (at(T.ID) && peek().text == "in" && advance() != null)) {
                val iter = expression()
                expect(T.RP, "')'")
                return SForEach(name, iter, statement())
            }
        }
        p = save
        val init: St? = when {
            match(T.SEMI) -> null
            at(T.VAR) -> varDecl()
            else -> {
                val e = expression()
                expect(T.SEMI, "';'")
                SExpr(e)
            }
        }
        val cond = if (at(T.SEMI)) null else expression()
        expect(T.SEMI, "';'")
        var incr: Ex? = null
        if (!at(T.RP)) {
            incr = expression()
            // allow "i++, j--"
            while (match(T.COMMA)) {
                val more = expression()
                val first = incr!!
                incr = ECommaPair(first, more)
            }
        }
        expect(T.RP, "')'")
        return SFor(init, cond, incr, statement())
    }

    // ----- expressions ---------------------------------------------------------------------

    private fun expression(): Ex = assignment()

    private fun assignment(): Ex {
        val start = peek().pos
        val left = ternary()
        val t = peekType()
        if (t == T.ASSIGN || t == T.PLUS_EQ || t == T.MINUS_EQ || t == T.STAR_EQ || t == T.SLASH_EQ || t == T.PERCENT_EQ) {
            val opTok = advance()
            if (left !is EVar && left !is EIndex && left !is EProp) {
                throw ScriptError("Invalid assignment target", opTok.pos)
            }
            val value = assignment()
            val op = when (t) {
                T.PLUS_EQ -> T.PLUS
                T.MINUS_EQ -> T.MINUS
                T.STAR_EQ -> T.STAR
                T.SLASH_EQ -> T.SLASH
                T.PERCENT_EQ -> T.PERCENT
                else -> null
            }
            return EAssign(left, op, value).also { it.pos = start }
        }
        return left
    }

    private fun ternary(): Ex {
        val c = logicOr()
        if (match(T.QUESTION)) {
            val a = assignment()
            expect(T.COLON, "':' in the conditional expression")
            val b = assignment()
            return ETern(c, a, b).also { it.pos = c.pos }
        }
        return c
    }

    private fun logicOr(): Ex {
        var l = logicAnd()
        while (at(T.OR)) {
            val pos = advance().pos
            l = ELogic(false, l, logicAnd()).also { it.pos = pos }
        }
        return l
    }

    private fun logicAnd(): Ex {
        var l = equality()
        while (at(T.AND)) {
            val pos = advance().pos
            l = ELogic(true, l, equality()).also { it.pos = pos }
        }
        return l
    }

    private fun equality(): Ex {
        var l = comparison()
        while (at(T.EQ) || at(T.NE)) {
            val op = advance()
            l = EBin(op.type, l, comparison()).also { it.pos = op.pos }
        }
        return l
    }

    private fun comparison(): Ex {
        var l = term()
        while (at(T.LT) || at(T.LE) || at(T.GT) || at(T.GE)) {
            val op = advance()
            l = EBin(op.type, l, term()).also { it.pos = op.pos }
        }
        return l
    }

    private fun term(): Ex {
        var l = factor()
        while (at(T.PLUS) || at(T.MINUS)) {
            val op = advance()
            l = EBin(op.type, l, factor()).also { it.pos = op.pos }
        }
        return l
    }

    private fun factor(): Ex {
        var l = unary()
        while (at(T.STAR) || at(T.SLASH) || at(T.PERCENT)) {
            val op = advance()
            l = EBin(op.type, l, unary()).also { it.pos = op.pos }
        }
        return l
    }

    private fun unary(): Ex {
        val t = peek()
        when (t.type) {
            T.BANG, T.MINUS, T.PLUS -> {
                advance()
                val e = unary()
                if (t.type == T.MINUS && e is ENum) return ENum(-e.v).also { it.pos = t.pos }
                if (t.type == T.PLUS) return e
                return EUn(t.type, e).also { it.pos = t.pos }
            }
            T.INC, T.DEC -> {
                advance()
                val target = unary()
                if (target !is EVar && target !is EIndex && target !is EProp) {
                    throw ScriptError("Invalid target for ${if (t.type == T.INC) "++" else "--"}", t.pos)
                }
                return EIncDec(target, if (t.type == T.INC) 1.0 else -1.0, true).also { it.pos = t.pos }
            }
            else -> return postfix()
        }
    }

    private fun postfix(): Ex {
        val e = call()
        val t = peek()
        if ((t.type == T.INC || t.type == T.DEC) && !t.nlBefore && (e is EVar || e is EIndex || e is EProp)) {
            advance()
            return EIncDec(e, if (t.type == T.INC) 1.0 else -1.0, false).also { it.pos = t.pos }
        }
        return e
    }

    private fun call(): Ex {
        var e = primary()
        while (true) {
            val t = peek()
            when (t.type) {
                T.LP -> {
                    // A '(' on a new line starts a new statement rather than a call.
                    if (t.nlBefore && e !is EVar && e !is EProp) return e
                    advance()
                    e = ECall(e, arguments()).also { it.pos = t.pos }
                }
                T.DOT -> {
                    advance()
                    val nameTok = advance()
                    if (nameTok.type != T.ID && !(nameTok.text.isNotEmpty() && nameTok.type != T.NUM && nameTok.type != T.STR)) {
                        p--
                        throw fail("Expected a name after '.'")
                    }
                    e = EProp(e, nameTok.text.intern()).also { it.pos = nameTok.pos }
                }
                T.LK -> {
                    if (t.nlBefore) return e
                    advance()
                    val idx = expression()
                    expect(T.RK, "']'")
                    e = EIndex(e, idx).also { it.pos = t.pos }
                }
                else -> return e
            }
        }
    }

    private fun arguments(): List<Ex> {
        if (match(T.RP)) return emptyList()
        val args = ArrayList<Ex>(4)
        do {
            args.add(expression())
        } while (match(T.COMMA))
        expect(T.RP, "')' after the arguments")
        return args
    }

    private fun isLambdaAhead(): Boolean {
        // at '(' : ( [var] id [= ...]? , ... ) =>   — only the simple "names then =>" shape is checked
        var q = p + 1
        if (toks[q].type == T.RP) return toks[q + 1].type == T.ARROW
        while (true) {
            if (toks[q].type == T.VAR) q++
            if (toks[q].type != T.ID) return false
            q++
            if (toks[q].type == T.COMMA) {
                q++
                continue
            }
            return toks[q].type == T.RP && toks[q + 1].type == T.ARROW
        }
    }

    private fun lambdaBody(names: List<String>, defaults: List<Ex?>, pos: Int): Ex {
        expect(T.ARROW, "'=>'")
        val body: List<St> = if (match(T.LB)) {
            blockBody()
        } else {
            val e = assignment()
            listOf(SReturn(e).also { it.pos = e.pos })
        }
        return EFn(FnDecl(null, names, defaults, body, pos)).also { it.pos = pos }
    }

    private fun primary(): Ex {
        val t = advance()
        val e: Ex = when (t.type) {
            T.NUM -> ENum(t.num)
            T.STR -> EStr(t.text)
            T.TRUE -> EBool(true)
            T.FALSE -> EBool(false)
            T.NULL -> ENull()
            T.THIS -> EThis()
            T.ID -> {
                if (at(T.ARROW)) return lambdaBody(listOf(t.text), listOf(null), t.pos)
                EVar(t.text)
            }
            T.NEW -> {
                // "new" is optional: `new Foo(1)` is the same as `Foo(1)`.
                return call()
            }
            T.LP -> {
                p--
                if (isLambdaAhead()) {
                    val (names, defaults) = params()
                    return lambdaBody(names, defaults, t.pos)
                }
                p++
                val inner = expression()
                expect(T.RP, "')'")
                return inner
            }
            T.LK -> {
                val items = ArrayList<Ex>()
                if (!at(T.RK)) {
                    do {
                        if (at(T.RK)) break
                        items.add(expression())
                    } while (match(T.COMMA))
                }
                expect(T.RK, "']' to close the array")
                EArr(items)
            }
            T.FUN -> {
                val name = if (at(T.ID)) advance().text else null
                EFn(function(name, t.pos))
            }
            else -> {
                p--
                throw fail("Expected an expression")
            }
        }
        e.pos = t.pos
        return e
    }
}

/** `a, b` inside a for-loop increment clause: evaluate both, keep the second. */
internal class ECommaPair(val first: Ex, val second: Ex) : Ex()
