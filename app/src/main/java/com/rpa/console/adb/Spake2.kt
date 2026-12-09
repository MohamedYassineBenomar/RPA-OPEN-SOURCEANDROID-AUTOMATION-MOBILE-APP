package com.rpa.console.adb

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Edwards25519 arithmetic, just enough for [Spake2]. Plain BigInteger maths: pairing runs it a few
 * times, once, so speed and constant time do not matter here.
 */
internal object Ed25519 {
    val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    /** The order of the prime-order subgroup. */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))

    private val TWO = BigInteger.valueOf(2)
    val D: BigInteger = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.multiply(TWO).mod(P)

    /** A square root of -1. */
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    /** A point in extended coordinates: x = X/Z, y = Y/Z, x·y = T/Z. */
    class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    val ZERO = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    /** The base point: y = 4/5, x even. */
    val BASE: Point = run {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        fromAffine(recoverX(y, false)!!, y)
    }

    private fun fromAffine(x: BigInteger, y: BigInteger) = Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))

    /** Unified addition for a = -1 (also correct for doubling). */
    fun add(a: Point, b: Point): Point {
        val pa = a.y.subtract(a.x).multiply(b.y.subtract(b.x)).mod(P)
        val pb = a.y.add(a.x).multiply(b.y.add(b.x)).mod(P)
        val c = a.t.multiply(D2).multiply(b.t).mod(P)
        val d = a.z.multiply(TWO).multiply(b.z).mod(P)
        val e = pb.subtract(pa)
        val f = d.subtract(c)
        val g = d.add(c)
        val h = pb.add(pa)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    fun negate(a: Point) = Point(P.subtract(a.x).mod(P), a.y, a.z, P.subtract(a.t).mod(P))

    /** [k]·[p] for any k ≥ 0 (not reduced: the curve's small-order part matters to SPAKE2). */
    fun mul(k: BigInteger, p: Point): Point {
        var r = ZERO
        for (i in k.bitLength() - 1 downTo 0) {
            r = add(r, r)
            if (k.testBit(i)) r = add(r, p)
        }
        return r
    }

    /** The standard 32-byte encoding: y little-endian, the top bit holding x's lowest bit. */
    fun encode(p: Point): ByteArray {
        val zi = p.z.modInverse(P)
        val x = p.x.multiply(zi).mod(P)
        val y = p.y.multiply(zi).mod(P)
        val out = littleEndian(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    /** Decodes [bytes]; null when they are not a point on the curve. */
    fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val sign = (bytes[31].toInt() and 0x80) != 0
        val copy = bytes.copyOf()
        copy[31] = (copy[31].toInt() and 0x7f).toByte()
        val y = fromLittleEndian(copy)
        if (y >= P) return null
        val x = recoverX(y, sign) ?: return null
        return fromAffine(x, y)
    }

    /** x for [y] with the given lowest bit, or null when there is none. */
    private fun recoverX(y: BigInteger, odd: Boolean): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val xx = u.multiply(v.modInverse(P)).mod(P)
        var x = xx.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).subtract(xx).mod(P).signum() != 0) x = x.multiply(SQRT_M1).mod(P)
        if (x.multiply(x).subtract(xx).mod(P).signum() != 0) return null
        if (x.signum() == 0 && odd) return null
        if (x.testBit(0) != odd) x = P.subtract(x)
        return x
    }

    fun littleEndian(v: BigInteger, size: Int): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(size)
        for (i in 0 until minOf(size, be.size)) out[i] = be[be.size - 1 - i]
        return out
    }

    fun fromLittleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())
}

/**
 * SPAKE2 over Edwards25519 exactly as BoringSSL does it (crypto/curve25519/spake25519.cc), which is
 * what Android's wireless debugging uses to check the pairing code. [alice] is the side that pairs
 * (adb's client); the phone's pairing service is the other side.
 *
 * [random] is 64 random bytes; [password] the pairing code followed by the TLS exported key.
 */
internal class Spake2(
    private val alice: Boolean,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    password: ByteArray,
    random: ByteArray,
) {
    private val privateKey: BigInteger = Ed25519.fromLittleEndian(random).mod(Ed25519.L).shiftLeft(3)
    private val passwordHash: ByteArray = MessageDigest.getInstance("SHA-512").digest(password)
    private val passwordScalar: BigInteger

    /** This side's message (32 bytes), to send to the other side. */
    val message: ByteArray

    init {
        // BoringSSL's "password scalar hack": multiples of the order are added so that the scalar is
        // a multiple of eight. Kept as is: the mask depends on it.
        var s = Ed25519.fromLittleEndian(passwordHash).mod(Ed25519.L)
        if (s.testBit(0)) s = s.add(Ed25519.L)
        if (s.testBit(1)) s = s.add(Ed25519.L.shiftLeft(1))
        if (s.testBit(2)) s = s.add(Ed25519.L.shiftLeft(2))
        passwordScalar = s
        val mask = Ed25519.mul(s, if (alice) M else N)
        message = Ed25519.encode(Ed25519.add(Ed25519.mul(privateKey, Ed25519.BASE), mask))
    }

    /** The shared 64-byte key from the other side's message, or null when it is not a valid point. */
    fun finish(theirMessage: ByteArray): ByteArray? {
        if (theirMessage.size != 32) return null
        val q = Ed25519.decode(theirMessage) ?: return null
        val peersMask = Ed25519.mul(passwordScalar, if (alice) N else M)
        val shared = Ed25519.encode(Ed25519.mul(privateKey, Ed25519.add(q, Ed25519.negate(peersMask))))
        val sha = MessageDigest.getInstance("SHA-512")
        fun put(data: ByteArray) {
            var l = data.size.toLong()
            val len = ByteArray(8)
            for (i in 0 until 8) {
                len[i] = (l and 0xff).toByte()
                l = l ushr 8
            }
            sha.update(len)
            sha.update(data)
        }
        if (alice) {
            put(myName); put(theirName); put(message); put(theirMessage)
        } else {
            put(theirName); put(myName); put(theirMessage); put(message)
        }
        put(shared)
        put(passwordHash)
        return sha.digest()
    }

    companion object {
        /** BoringSSL's fixed points M and N (see spake25519.cc). */
        val M: Ed25519.Point = Ed25519.decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        val N: Ed25519.Point = Ed25519.decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!

        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
