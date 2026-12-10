package com.rpa.console.adb

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

/**
 * Runs one shell command through Android's wireless debugging on this phone, with a key paired
 * before ([AdbPairing]): the adb protocol's CNXN, then TLS (STLS), then OPEN "shell:…".
 */
internal class AdbShell(private val port: Int, private val key: AdbKey) : Cancellable {
    @Volatile
    private var socket: Socket? = null

    override fun cancel() {
        try {
            socket?.close()
        } catch (e: IOException) {
            // closed already
        }
    }

    /** Runs [command] and returns what it printed. Throws an IOException when the connection fails. */
    fun run(command: String): String {
        Socket().also { socket = it }.use { plain ->
            plain.tcpNoDelay = true
            plain.connect(InetSocketAddress(AdbPairing.LOCALHOST, port), AdbPairing.CONNECT_TIMEOUT_MS)
            plain.soTimeout = AdbPairing.READ_TIMEOUT_MS
            var input: InputStream = plain.getInputStream()
            var output: OutputStream = plain.getOutputStream()
            write(output, A_CNXN, A_VERSION, MAX_DATA, "host::\u0000".toByteArray())
            var m = read(input)
            if (m.command == A_STLS) {
                write(output, A_STLS, A_STLS_VERSION, 0, null)
                val tls = key.sslContext.socketFactory.createSocket(plain, AdbPairing.LOCALHOST, port, true) as SSLSocket
                tls.enabledProtocols = arrayOf("TLSv1.3")
                tls.startHandshake()
                input = tls.inputStream
                output = tls.outputStream
                m = read(input)
            }
            if (m.command == A_AUTH) throw IOException("this phone asks for USB-style authorisation")
            if (m.command != A_CNXN) throw IOException("unexpected reply ${m.command.toString(16)}")

            val local = 1
            write(output, A_OPEN, local, 0, "shell:$command\u0000".toByteArray())
            val out = StringBuilder()
            while (true) {
                m = read(input)
                when (m.command) {
                    A_OKAY -> {}
                    A_WRTE -> {
                        out.append(String(m.data, Charsets.UTF_8))
                        write(output, A_OKAY, local, m.arg0, null)
                    }
                    A_CLSE -> {
                        write(output, A_CLSE, local, m.arg0, null)
                        return out.toString()
                    }
                    else -> throw IOException("unexpected message ${m.command.toString(16)}")
                }
            }
        }
    }

    private class Message(val command: Int, val arg0: Int, val data: ByteArray)

    private fun write(out: OutputStream, command: Int, arg0: Int, arg1: Int, data: ByteArray?) {
        val d = data ?: ByteArray(0)
        val b = ByteBuffer.allocate(24 + d.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(command).putInt(arg0).putInt(arg1).putInt(d.size).putInt(d.sumOf { it.toInt() and 0xff })
            .putInt(command xor -1).put(d)
        out.write(b.array())
        out.flush()
    }

    private fun read(input: InputStream): Message {
        val din = DataInputStream(input)
        val head = ByteArray(24)
        din.readFully(head)
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int
        val arg0 = b.int
        b.int // arg1
        val length = b.int
        b.int // checksum
        val magic = b.int
        if (magic != command xor -1 || length < 0 || length > 1024 * 1024) throw IOException("bad adb message")
        val data = ByteArray(length)
        din.readFully(data)
        return Message(command, arg0, data)
    }

    companion object {
        private const val A_CNXN = 0x4e584e43
        private const val A_AUTH = 0x48545541
        private const val A_OPEN = 0x4e45504f
        private const val A_OKAY = 0x59414b4f
        private const val A_CLSE = 0x45534c43
        private const val A_WRTE = 0x45545257
        private const val A_STLS = 0x534c5453
        private const val A_VERSION = 0x01000000
        private const val A_STLS_VERSION = 0x01000000
        private const val MAX_DATA = 4096
    }
}
