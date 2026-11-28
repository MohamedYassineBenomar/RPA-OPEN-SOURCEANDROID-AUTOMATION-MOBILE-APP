package com.rpa.engine

/** Token types of the script language. */
internal enum class T {
    NUM, STR, ID,
    VAR, FUN, IF, ELSE, WHILE, FOR, DO, RETURN, BREAK, CONTINUE,
    TRUE, FALSE, NULL, AND, OR, CLASS, THIS, NEW, STATIC,
    LP, RP, LB, RB, LK, RK, COMMA, SEMI, DOT, COLON, QUESTION,
    PLUS, MINUS, STAR, SLASH, PERCENT, BANG, ASSIGN,
    EQ, NE, LT, LE, GT, GE,
    PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ, INC, DEC, ARROW,
    EOF
}

internal class Token(
    @JvmField val type: T,
    @JvmField val text: String,
    @JvmField val num: Double,
    /** Character offset of the token start in the source. */
    @JvmField val pos: Int,
    /** True when at least one line break separates this token from the previous one. */
    @JvmField val nlBefore: Boolean,
)

internal class Lexer(private val src: String) {
    private var i = 0
    private var nl = false

    fun tokenize(): ArrayList<Token> {
        val out = ArrayList<Token>(src.length / 3 + 16)
        while (true) {
            val t = next()
            out.add(t)
            if (t.type == T.EOF) return out
        }
    }

    private fun tok(type: T, start: Int, text: String = "", num: Double = 0.0): Token {
        val t = Token(type, text, num, start, nl)
        nl = false
        return t
    }

    private fun skipSpace() {
        while (i < src.length) {
            val c = src[i]
            if (c == '\n') {
                nl = true
                i++
            } else if (c == ' ' || c == '\t' || c == '\r' || c == ' ' || c == '﻿' || c == '​') {
                i++
            } else if (c == '/' && i + 1 < src.length && src[i + 1] == '/') {
                while (i < src.length && src[i] != '\n') i++
            } else if (c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                val start = i
                i += 2
                while (true) {
                    if (i + 1 >= src.length) throw ScriptError("Unterminated /* comment", start)
                    if (src[i] == '*' && src[i + 1] == '/') break
                    if (src[i] == '\n') nl = true
                    i++
                }
                i += 2
            } else {
                return
            }
        }
    }

    private fun next(): Token {
        skipSpace()
        if (i >= src.length) return tok(T.EOF, src.length)
        val start = i
        val c = src[i]
        if (c in '0'..'9' || (c == '.' && i + 1 < src.length && src[i + 1] in '0'..'9')) return number(start)
        if (isIdentStart(c)) {
            i++
            while (i < src.length && isIdentPart(src[i])) i++
            val word = src.substring(start, i)
            val kw = KEYWORDS[word]
            return if (kw != null) tok(kw, start, word) else tok(T.ID, start, word.intern())
        }
        if (c == '"' || c == '\'' || c == '“' || c == '”') return string(start, c)
        i++
        val n = if (i < src.length) src[i] else '\u0000'
        return when (c) {
            '(' -> tok(T.LP, start)
            ')' -> tok(T.RP, start)
            '{' -> tok(T.LB, start)
            '}' -> tok(T.RB, start)
            '[' -> tok(T.LK, start)
            ']' -> tok(T.RK, start)
            ',' -> tok(T.COMMA, start)
            ';' -> tok(T.SEMI, start)
            '.' -> tok(T.DOT, start)
            ':' -> tok(T.COLON, start)
            '?' -> tok(T.QUESTION, start)
            '+' -> if (n == '+') two(T.INC, start) else if (n == '=') two(T.PLUS_EQ, start) else tok(T.PLUS, start)
            '-' -> if (n == '-') two(T.DEC, start) else if (n == '=') two(T.MINUS_EQ, start) else tok(T.MINUS, start)
            '*' -> if (n == '=') two(T.STAR_EQ, start) else tok(T.STAR, start)
            '/' -> if (n == '=') two(T.SLASH_EQ, start) else tok(T.SLASH, start)
            '%' -> if (n == '=') two(T.PERCENT_EQ, start) else tok(T.PERCENT, start)
            '!' -> if (n == '=') {
                i++
                if (i < src.length && src[i] == '=') i++
                tok(T.NE, start)
            } else tok(T.BANG, start)
            '=' -> if (n == '=') {
                i++
                if (i < src.length && src[i] == '=') i++
                tok(T.EQ, start)
            } else if (n == '>') two(T.ARROW, start) else tok(T.ASSIGN, start)
            '<' -> if (n == '=') two(T.LE, start) else tok(T.LT, start)
            '>' -> if (n == '=') two(T.GE, start) else tok(T.GT, start)
            '&' -> if (n == '&') two(T.AND, start) else throw ScriptError("Unexpected character '&'", start)
            '|' -> if (n == '|') two(T.OR, start) else throw ScriptError("Unexpected character '|'", start)
            else -> throw ScriptError("Unexpected character '$c'", start)
        }
    }

    private fun two(type: T, start: Int): Token {
        i++
        return tok(type, start)
    }

    private fun number(start: Int): Token {
        if (src[i] == '0' && i + 1 < src.length && (src[i + 1] == 'x' || src[i + 1] == 'X') &&
            i + 2 < src.length && isHex(src[i + 2])
        ) {
            i += 2
            val hs = i
            while (i < src.length && isHex(src[i])) i++
            return tok(T.NUM, start, src.substring(start, i), src.substring(hs, i).toLong(16).toDouble())
        }
        while (i < src.length && src[i] in '0'..'9') i++
        if (i + 1 < src.length && src[i] == '.' && src[i + 1] in '0'..'9') {
            i++
            while (i < src.length && src[i] in '0'..'9') i++
        }
        if (i < src.length && (src[i] == 'e' || src[i] == 'E')) {
            var j = i + 1
            if (j < src.length && (src[j] == '+' || src[j] == '-')) j++
            if (j < src.length && src[j] in '0'..'9') {
                while (j < src.length && src[j] in '0'..'9') j++
                // Only an exponent when it does not run straight into a word, e.g. "1else".
                if (j >= src.length || !isIdentPart(src[j])) i = j
            }
        }
        val text = src.substring(start, i)
        val v = text.toDoubleOrNull() ?: throw ScriptError("Bad number '$text'", start)
        return tok(T.NUM, start, text, v)
    }

    private fun string(start: Int, open: Char): Token {
        val close = when (open) {
            '“', '”' -> '”'
            else -> open
        }
        i++
        val sb = StringBuilder()
        while (true) {
            if (i >= src.length) throw ScriptError("Unterminated string", start)
            val c = src[i++]
            if (c == close || (open != '\'' && open != '"' && c == '“')) break
            if (c == '\\' && i < src.length) {
                when (val e = src[i++]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    '0' -> sb.append('\u0000')
                    'u' -> {
                        if (i + 4 <= src.length && (0 until 4).all { isHex(src[i + it]) }) {
                            sb.append(src.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        } else sb.append("\\u")
                    }
                    else -> sb.append(e)
                }
            } else {
                sb.append(c)
            }
        }
        return tok(T.STR, start, sb.toString())
    }

    private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
    private fun isIdentStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '$' || c.code > 0x7F && c.isLetter()
    private fun isIdentPart(c: Char) = isIdentStart(c) || c in '0'..'9'

    companion object {
        val KEYWORDS: Map<String, T> = hashMapOf(
            "var" to T.VAR, "fun" to T.FUN, "function" to T.FUN, "if" to T.IF, "else" to T.ELSE,
            "while" to T.WHILE, "for" to T.FOR, "do" to T.DO, "return" to T.RETURN,
            "break" to T.BREAK, "continue" to T.CONTINUE, "true" to T.TRUE, "false" to T.FALSE,
            "null" to T.NULL, "nil" to T.NULL, "and" to T.AND, "or" to T.OR, "class" to T.CLASS,
            "this" to T.THIS, "new" to T.NEW, "static" to T.STATIC,
        )
    }
}
