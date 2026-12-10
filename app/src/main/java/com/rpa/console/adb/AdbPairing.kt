package com.rpa.console.adb

import android.net.ssl.SSLSockets
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/** The pairing code was not the one the phone shows. */
internal class WrongPairingCode : IOException("wrong pairing code")

/** A connection that another thread can break off. */
internal interface Cancellable {
    fun cancel()
}

/**
 * Pairs [key] with Android's wireless debugging on this phone, as `adb pair` does (adb's
 * pairing_connection.cpp): TLS 1.3, then SPAKE2 on the pairing code plus a key exported from the TLS
 * session, then each side's public key, sealed with AES-128-GCM. Needs Android 12 (exporting the
 * TLS key has a public API from then on).
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class AdbPairing(private val port: Int, private val code: String, private val key: AdbKey, private val name: String) : Cancellable {
    @Volatile
    private var socket: Socket? = null

    /** Closes the connection, so that a [pair] waiting for an answer stops with an IOException. */
    override fun cancel() {
        try {
            socket?.close()
        } catch (e: IOException) {
            // closed already
        }
    }

    /** Pairs, or throws: [WrongPairingCode], or an IOException when the pairing service cannot be reached. */
    fun pair() {
        Socket().also { socket = it }.use { plain ->
            plain.tcpNoDelay = true
            plain.connect(InetSocketAddress(LOCALHOST, port), CONNECT_TIMEOUT_MS)
            plain.soTimeout = READ_TIMEOUT_MS
            val tls = key.sslContext.socketFactory.createSocket(plain, LOCALHOST, port, true) as SSLSocket
            tls.enabledProtocols = arrayOf("TLSv1.3")
            tls.startHandshake()
            val exported = SSLSockets.exportKeyingMaterial(tls, EXPORTED_KEY_LABEL, null, EXPORTED_KEY_SIZE)
                ?: throw IOException("TLS key export failed")
            val input = DataInputStream(tls.inputStream)
            val output = tls.outputStream

            val random = ByteArray(64).also { SecureRandom().nextBytes(it) }
            val spake = Spake2(true, CLIENT_NAME, SERVER_NAME, code.toByteArray(Charsets.UTF_8) + exported, random)
            output.write(header(TYPE_SPAKE2_MSG, spake.message.size) + spake.message)
            output.flush()
            val theirs = read(input, TYPE_SPAKE2_MSG)
            val secret = spake.finish(theirs) ?: throw IOException("bad SPAKE2 message")
            val cipher = PairingCipher(secret)

            // Our public key, in a fixed-size PeerInfo: type 0 (RSA public key), then the key text.
            val peerInfo = ByteArray(MAX_PEER_INFO)
            val pub = key.adbPublicKey(name)
            pub.copyInto(peerInfo, 1, 0, minOf(pub.size, MAX_PEER_INFO - 1))
            val sealed = cipher.seal(peerInfo)
            output.write(header(TYPE_PEER_INFO, sealed.size) + sealed)
            output.flush()
            val reply = try {
                read(input, TYPE_PEER_INFO)
            } catch (e: IOException) {
                // A wrong code: the phone cannot open our key and closes the connection.
                throw WrongPairingCode()
            }
            cipher.open(reply) ?: throw WrongPairingCode()
        }
    }

    private fun header(type: Int, size: Int): ByteArray =
        ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).put(VERSION.toByte()).put(type.toByte()).putInt(size).array()

    private fun read(input: DataInputStream, type: Int): ByteArray {
        val head = ByteArray(6)
        input.readFully(head)
        val b = ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN)
        val version = b.get().toInt()
        val got = b.get().toInt()
        val size = b.int
        if (version != VERSION || got != type || size <= 0 || size > MAX_PEER_INFO * 2) {
            throw IOException("unexpected pairing packet: version $version, type $got, size $size")
        }
        return ByteArray(size).also { input.readFully(it) }
    }

    /** adb's Aes128Gcm: the key from HKDF-SHA256, a 12-byte nonce counting messages in each direction. */
    class PairingCipher(secret: ByteArray) {
        private val key = SecretKeySpec(hkdfSha256(secret, ByteArray(0), HKDF_INFO.toByteArray(), 16), "AES")
        private var sent = 0L
        private var received = 0L

        fun seal(plain: ByteArray): ByteArray = crypt(Cipher.ENCRYPT_MODE, sent++, plain)!!

        fun open(sealed: ByteArray): ByteArray? = try {
            crypt(Cipher.DECRYPT_MODE, received, sealed).also { received++ }
        } catch (e: java.security.GeneralSecurityException) {
            null
        }

        private fun crypt(mode: Int, counter: Long, data: ByteArray): ByteArray? {
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(counter).array()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(mode, key, GCMParameterSpec(128, nonce))
            return c.doFinal(data)
        }
    }

    companion object {
        const val LOCALHOST = "127.0.0.1"
        private const val VERSION = 1
        private const val TYPE_SPAKE2_MSG = 0
        private const val TYPE_PEER_INFO = 1
        private const val MAX_PEER_INFO = 8192
        private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
        private const val EXPORTED_KEY_SIZE = 64
        private const val HKDF_INFO = "adb pairing_auth aes-128-gcm key"
        private val CLIENT_NAME = "adb pair client\u0000".toByteArray()
        private val SERVER_NAME = "adb pair server\u0000".toByteArray()
        const val CONNECT_TIMEOUT_MS = 5000
        const val READ_TIMEOUT_MS = 15000

        /** HKDF (RFC 5869) with SHA-256; an empty [salt] means a zero salt. */
        fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            val out = ByteArray(length)
            var t = ByteArray(0)
            var done = 0
            var i = 1
            while (done < length) {
                mac.update(t)
                mac.update(info)
                mac.update(i.toByte())
                t = mac.doFinal()
                val n = minOf(t.size, length - done)
                t.copyInto(out, done, 0, n)
                done += n
                i++
            }
            return out
        }
    }
}
