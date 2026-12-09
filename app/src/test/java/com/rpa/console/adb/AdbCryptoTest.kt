package com.rpa.console.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

class AdbCryptoTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun curveBasics() {
        assertEquals("5866666666666666666666666666666666666666666666666666666666666666", hex(Ed25519.encode(Ed25519.BASE)))
        // The base point has the prime order L.
        assertEquals(hex(Ed25519.encode(Ed25519.ZERO)), hex(Ed25519.encode(Ed25519.mul(Ed25519.L, Ed25519.BASE))))
        // Addition agrees with multiplication, and decoding undoes encoding.
        val a = Ed25519.mul(BigInteger.valueOf(1234567), Ed25519.BASE)
        val b = Ed25519.mul(BigInteger.valueOf(7654321), Ed25519.BASE)
        assertEquals(hex(Ed25519.encode(Ed25519.mul(BigInteger.valueOf(8888888), Ed25519.BASE))), hex(Ed25519.encode(Ed25519.add(a, b))))
        assertEquals(hex(Ed25519.encode(a)), hex(Ed25519.encode(Ed25519.decode(Ed25519.encode(a))!!)))
        assertEquals(hex(Ed25519.encode(Ed25519.ZERO)), hex(Ed25519.encode(Ed25519.add(a, Ed25519.negate(a)))))
        // 2 is not a valid y (no x exists for it).
        assertNull(Ed25519.decode(Ed25519.littleEndian(BigInteger.valueOf(2), 32)))
    }

    /** BoringSSL's M and N, with the coordinates its source documents. */
    @Test
    fun spake2PointsAreBoringSslOnes() {
        fun affine(p: Ed25519.Point): Pair<BigInteger, BigInteger> {
            val zi = p.z.modInverse(Ed25519.P)
            return Pair(p.x.multiply(zi).mod(Ed25519.P), p.y.multiply(zi).mod(Ed25519.P))
        }
        assertEquals(
            Pair(
                BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
                BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"),
            ),
            affine(Spake2.M),
        )
        assertEquals(
            Pair(
                BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
                BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"),
            ),
            affine(Spake2.N),
        )
        // And they come out of the generator BoringSSL documents: SHA-256 of the seed, again and
        // again, until the bytes decode to a point.
        fun genpoint(seed: String): String {
            var v = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
            while (true) {
                Ed25519.decode(v)?.let { return hex(Ed25519.encode(it)) }
                v = MessageDigest.getInstance("SHA-256").digest(v)
            }
        }
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", genpoint("edwards25519 point generation seed (M)"))
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", genpoint("edwards25519 point generation seed (N)"))
    }

    @Test
    fun spake2SidesAgreeOnlyWithTheSamePassword() {
        val client = "adb pair client\u0000".toByteArray()
        val server = "adb pair server\u0000".toByteArray()
        val rnd = Random(42)
        repeat(3) {
            val pw = "123456".toByteArray() + rnd.nextBytes(64)
            val a = Spake2(true, client, server, pw, rnd.nextBytes(64))
            val b = Spake2(false, server, client, pw, rnd.nextBytes(64))
            val ka = a.finish(b.message)
            val kb = b.finish(a.message)
            assertNotNull(ka)
            assertEquals(64, ka!!.size)
            assertArrayEquals(ka, kb)
            val wrong = Spake2(false, server, client, "654321".toByteArray() + pw.copyOfRange(6, pw.size), rnd.nextBytes(64))
            val kw = Spake2(true, client, server, pw, rnd.nextBytes(64)).let { c -> Pair(c.finish(wrong.message), wrong.finish(c.message)) }
            assertFalse(kw.first!!.contentEquals(kw.second!!))
        }
        assertNull(Spake2(true, client, server, ByteArray(6), ByteArray(64)).finish(ByteArray(31)))
    }

    /** RFC 5869, test cases 1 and 3 (SHA-256). */
    @Test
    fun hkdfMatchesRfc5869() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex(AdbPairing.hkdfSha256(ikm, salt, info, 42)),
        )
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            hex(AdbPairing.hkdfSha256(ikm, ByteArray(0), ByteArray(0), 42)),
        )
    }

    @Test
    fun pairingCipherSealsInOrderAndRejectsTampering() {
        val secret = Random(1).nextBytes(64)
        val ours = AdbPairing.PairingCipher(secret)
        val theirs = AdbPairing.PairingCipher(secret)
        val first = ours.seal("one".toByteArray())
        val second = ours.seal("two".toByteArray())
        assertEquals(3 + 16, first.size)
        assertEquals("one", String(theirs.open(first)!!))
        assertEquals("two", String(theirs.open(second)!!))
        val bad = ours.seal("three".toByteArray()).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(theirs.open(bad))
        assertNull(AdbPairing.PairingCipher(Random(2).nextBytes(64)).open(first))
    }

    @Test
    fun keyIsKeptAndEncodedTheAdbWay() {
        val dir = Files.createTempDirectory("adbkey").toFile()
        try {
            val file = File(dir, "adb/key")
            val key = AdbKey.load(file)
            assertTrue(file.isFile)
            assertEquals(key.publicKey.modulus, AdbKey.load(file).publicKey.modulus)

            val raw = AdbKey.adbEncoded(key.publicKey)
            assertEquals(524, raw.size)
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(64, b.int)
            val n0inv = b.int.toLong() and 0xffffffffL
            val n = key.publicKey.modulus
            val r32 = BigInteger.ONE.shiftLeft(32)
            assertEquals(r32.subtract(BigInteger.ONE), n.mod(r32).multiply(BigInteger.valueOf(n0inv)).mod(r32))
            val modulus = ByteArray(256).also { b.get(it) }
            assertEquals(n, BigInteger(1, modulus.reversedArray()))
            b.position(4 + 4 + 256 + 256)
            assertEquals(65537, b.int)

            val text = String(key.adbPublicKey("rpa-console@phone"))
            assertTrue(text.endsWith(" rpa-console@phone\u0000"))
            assertArrayEquals(raw, Base64.getDecoder().decode(text.substringBefore(' ')))

            // The certificate is a valid self-signed one for this key.
            key.certificate.verify(key.publicKey)
            assertEquals(key.publicKey, key.certificate.publicKey)
        } finally {
            dir.deleteRecursively()
        }
    }
}
