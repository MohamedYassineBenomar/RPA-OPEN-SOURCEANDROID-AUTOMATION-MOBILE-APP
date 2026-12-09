package com.rpa.console.adb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * The key RPA Console pairs with Android's wireless debugging: an RSA key kept in the app's private
 * files, its adb public key format, and a self-signed certificate for TLS.
 */
internal class AdbKey private constructor(private val privateKey: RSAPrivateCrtKey) {
    val publicKey: RSAPublicKey = KeyFactory.getInstance("RSA")
        .generatePublic(RSAPublicKeySpec(privateKey.modulus, privateKey.publicExponent)) as RSAPublicKey

    val certificate: X509Certificate by lazy {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(selfSigned(publicKey, privateKey))) as X509Certificate
    }

    /** The public key as adb writes it in adb_keys: base64 of its RSAPublicKey struct, a name, a NUL. */
    fun adbPublicKey(name: String): ByteArray =
        (Base64.getEncoder().encodeToString(adbEncoded(publicKey)) + " " + name + "\u0000").toByteArray(Charsets.UTF_8)

    /** TLS 1.3 with this key as the client certificate; any server certificate is accepted (it is the phone itself). */
    val sslContext: SSLContext by lazy {
        SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(keyManager()), arrayOf(trustAll()), SecureRandom()) }
    }

    private fun keyManager() = object : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            if (keyTypes == null || keyTypes.any { it.equals("RSA", true) }) ALIAS else null

        override fun getCertificateChain(alias: String?) = if (alias == ALIAS) arrayOf(certificate) else null
        override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) privateKey else null
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    @Suppress("CustomX509TrustManager")
    private fun trustAll() = object : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val ALIAS = "rpa"
        private const val MODULUS_BYTES = 256

        /** The key saved in [file], or a new one saved there. */
        fun load(file: File): AdbKey {
            if (file.isFile) {
                try {
                    val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(file.readBytes()))
                    if (key is RSAPrivateCrtKey) return AdbKey(key)
                } catch (e: Exception) {
                    // unreadable: make a new one
                }
            }
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            val key = generator.generateKeyPair().private as RSAPrivateCrtKey
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(key.encoded)
            tmp.renameTo(file)
            return AdbKey(key)
        }

        /**
         * adb's RSAPublicKey struct (system/core/libcrypto_utils/android_pubkey.cpp), little-endian:
         * modulus size in words, n0inv = -1/n mod 2^32, modulus, R² mod n with R = 2^2048, exponent.
         */
        fun adbEncoded(key: RSAPublicKey): ByteArray {
            val n = key.modulus
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
            val rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8).modPow(BigInteger.valueOf(2), n)
            val buffer = ByteBuffer.allocate(4 + 4 + MODULUS_BYTES * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(MODULUS_BYTES / 4)
            buffer.putInt(n0inv.toInt())
            buffer.put(Ed25519.littleEndian(n, MODULUS_BYTES))
            buffer.put(Ed25519.littleEndian(rr, MODULUS_BYTES))
            buffer.putInt(key.publicExponent.toInt())
            return buffer.array()
        }

        // ----- a minimal self-signed X.509 certificate, in DER --------------------------------------

        private val SHA256_WITH_RSA = der(0x30, oid("1.2.840.113549.1.1.11") + byteArrayOf(0x05, 0x00))

        fun selfSigned(publicKey: RSAPublicKey, privateKey: PrivateKey): ByteArray {
            val name = der(0x30, der(0x31, der(0x30, oid("2.5.4.3") + der(0x0c, "RPA Console".toByteArray()))))
            val validity = der(0x30, der(0x17, "200101000000Z".toByteArray()) + der(0x18, "20991231235959Z".toByteArray()))
            val tbs = der(
                0x30,
                der(0xa0, der(0x02, byteArrayOf(2))) + // version 3
                    der(0x02, byteArrayOf(1)) + // serial number
                    SHA256_WITH_RSA + name + validity + name +
                    publicKey.encoded, // SubjectPublicKeyInfo
            )
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(privateKey)
                update(tbs)
                sign()
            }
            return der(0x30, tbs + SHA256_WITH_RSA + der(0x03, byteArrayOf(0) + signature))
        }

        private fun der(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val n = content.size
            when {
                n < 0x80 -> out.write(n)
                n < 0x100 -> { out.write(0x81); out.write(n) }
                n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
                else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun oid(dotted: String): ByteArray {
            val parts = dotted.split('.').map { it.toLong() }
            val out = ByteArrayOutputStream()
            out.write((parts[0] * 40 + parts[1]).toInt())
            for (p in parts.drop(2)) {
                val bytes = mutableListOf<Int>()
                var v = p
                do {
                    bytes.add(0, (v and 0x7f).toInt())
                    v = v shr 7
                } while (v > 0)
                bytes.forEachIndexed { i, b -> out.write(if (i < bytes.size - 1) b or 0x80 else b) }
            }
            return der(0x06, out.toByteArray())
        }
    }
}
