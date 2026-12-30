package be.digitalia.mediasession2mqtt.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The device refused the key, or nobody answered the authorization dialog. */
class AdbAuthException : IOException("ADB authorization refused")

/**
 * Minimal ADB client, used by the application to talk to the ADB daemon of its own device
 * ("network debugging"). One stream at a time, blocking: call it from a background thread.
 */
class AdbClient private constructor(private val socket: Socket) : Closeable {
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private var maxData = DEFAULT_MAX_DATA
    private var nextLocalId = 1

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray = EMPTY, length: Int = payload.size) {
        var checksum = 0
        for (i in 0 until length) checksum += payload[i].toInt() and 0xff
        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(length).putInt(checksum).putInt(command.inv())
        output.write(header.array())
        output.write(payload, 0, length)
        output.flush()
    }

    private fun receive(): Message {
        val header = ByteArray(HEADER_SIZE)
        input.readFully(header)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val length = buffer.int
        if (length < 0 || length > MAX_PAYLOAD) throw IOException("Invalid ADB message")
        val payload = ByteArray(length)
        input.readFully(payload)
        return Message(command, arg0, arg1, payload)
    }

    private fun handshake(key: AdbKey, authorizationTimeoutMillis: Int) {
        send(A_CNXN, VERSION, DEFAULT_MAX_DATA, "host::\u0000".toByteArray())
        var signed = false
        var publicKeySent = false
        while (true) {
            val message = try {
                receive()
            } catch (e: IOException) {
                if (publicKeySent) throw AdbAuthException() else throw e
            }
            when (message.command) {
                A_CNXN -> {
                    maxData = message.arg1.coerceIn(1024, MAX_PAYLOAD)
                    return
                }

                A_AUTH -> {
                    if (message.arg0 != AUTH_TOKEN) throw IOException("Unexpected ADB authentication message")
                    when {
                        !signed -> {
                            send(A_AUTH, AUTH_SIGNATURE, 0, key.sign(message.payload))
                            signed = true
                        }
                        // The key is unknown: offer it, the device asks the user to authorize it
                        !publicKeySent -> {
                            socket.soTimeout = authorizationTimeoutMillis
                            send(A_AUTH, AUTH_RSA_PUBLIC_KEY, 0, key.encodedPublicKey())
                            publicKeySent = true
                        }

                        else -> throw AdbAuthException()
                    }
                }

                else -> throw IOException("ADB connection refused")
            }
        }
    }

    /**
     * Open [destination] (e.g. "shell:ls"), optionally write [size] bytes of [data] to it,
     * and return everything it prints until it closes.
     */
    fun execute(destination: String, data: InputStream? = null, size: Long = 0L): String {
        val localId = nextLocalId++
        send(A_OPEN, localId, 0, "$destination\u0000".toByteArray())
        val result = ByteArrayOutputStream()
        val chunk = ByteArray(minOf(maxData, CHUNK_SIZE))
        var remaining = if (data == null) 0L else size
        var remoteId = 0

        fun writeNextChunk() {
            if (remaining <= 0L) return
            val read = data!!.read(chunk, 0, minOf(chunk.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("Unexpected end of the data to send")
            remaining -= read
            send(A_WRTE, localId, remoteId, chunk, read)
        }

        while (true) {
            val message = receive()
            // Leftovers of a previous stream
            if (message.arg1 != localId) continue
            when (message.command) {
                A_OKAY -> {
                    remoteId = message.arg0
                    writeNextChunk()
                }

                A_WRTE -> {
                    if (result.size() < MAX_OUTPUT) result.write(message.payload)
                    send(A_OKAY, localId, message.arg0)
                }

                A_CLSE -> {
                    if (remoteId == 0 && message.arg0 == 0) throw IOException("ADB refused to run the command")
                    send(A_CLSE, localId, message.arg0)
                    return result.toString("UTF-8")
                }
            }
        }
    }

    fun shell(command: String): String = execute("shell:$command")

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        const val DEFAULT_PORT = 5555
        private const val HEADER_SIZE = 24
        private const val VERSION = 0x01000000
        private const val DEFAULT_MAX_DATA = 256 * 1024
        private const val MAX_PAYLOAD = 1024 * 1024
        private const val CHUNK_SIZE = 64 * 1024
        private const val MAX_OUTPUT = 256 * 1024
        private val EMPTY = ByteArray(0)

        internal const val A_CNXN = 0x4e584e43
        internal const val A_AUTH = 0x48545541
        internal const val A_OPEN = 0x4e45504f
        internal const val A_OKAY = 0x59414b4f
        internal const val A_CLSE = 0x45534c43
        internal const val A_WRTE = 0x45545257
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSA_PUBLIC_KEY = 3

        fun connect(
            key: AdbKey,
            host: String = "127.0.0.1",
            port: Int = DEFAULT_PORT,
            timeoutMillis: Int = 30_000,
            authorizationTimeoutMillis: Int = 60_000
        ): AdbClient {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), 3_000)
                socket.soTimeout = timeoutMillis
                return AdbClient(socket).also {
                    it.handshake(key, authorizationTimeoutMillis)
                    socket.soTimeout = timeoutMillis
                }
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }
    }
}
