package be.digitalia.mediasession2mqtt

import be.digitalia.mediasession2mqtt.adb.AdbAuthException
import be.digitalia.mediasession2mqtt.adb.AdbClient
import be.digitalia.mediasession2mqtt.adb.AdbKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataInputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import kotlin.concurrent.thread

private class Packet(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

/** Just enough of adbd: unknown key, authorization dialog, then one stream. */
private class FakeAdbd(private val accept: Boolean) : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    val token = ByteArray(20) { it.toByte() }
    var signature = ByteArray(0)
    var publicKey = ""
    var destination = ""
    var received = ByteArray(0)
    var failure: Throwable? = null

    private val worker = thread {
        try {
            server.accept().use(::serve)
        } catch (e: Throwable) {
            failure = e
        }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        fun read(): Packet {
            val header = ByteArray(24).also { input.readFully(it) }
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buffer.int
            val arg0 = buffer.int
            val arg1 = buffer.int
            val length = buffer.int
            val checksum = buffer.int
            assertEquals(command.inv(), buffer.int)
            val payload = ByteArray(length).also { input.readFully(it) }
            assertEquals(checksum, payload.sumOf { it.toInt() and 0xff })
            return Packet(command, arg0, arg1, payload)
        }

        fun write(command: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
                .putInt(payload.sumOf { it.toInt() and 0xff }).putInt(command.inv())
            output.write(header.array())
            output.write(payload)
            output.flush()
        }

        assertEquals(AdbClient.A_CNXN, read().command)
        write(AdbClient.A_AUTH, 1, 0, token)
        signature = read().payload
        write(AdbClient.A_AUTH, 1, 0, token)
        val key = read()
        assertEquals(3, key.arg0)
        publicKey = String(key.payload)
        if (!accept) return
        write(AdbClient.A_CNXN, 0x01000000, 4096, "device::".toByteArray())

        val open = read()
        destination = String(open.payload).trimEnd('\u0000')
        write(AdbClient.A_OKAY, 7, open.arg0)
        val size = destination.substringAfter("-S ", "0").toInt()
        while (received.size < size) {
            val data = read()
            assertEquals(AdbClient.A_WRTE, data.command)
            received += data.payload
            write(AdbClient.A_OKAY, 7, open.arg0)
        }
        write(AdbClient.A_WRTE, 7, open.arg0, "Success\n".toByteArray())
        assertEquals(AdbClient.A_OKAY, read().command)
        write(AdbClient.A_CLSE, 7, open.arg0)
        assertEquals(AdbClient.A_CLSE, read().command)
    }

    override fun close() {
        worker.join(5_000)
        server.close()
        failure?.let { throw AssertionError("fake adbd failed", it) }
    }
}

class AdbClientTest {
    private val key = AdbKey.generate()

    /** Rebuild the public key from the Android format and check what the device would check. */
    private fun verify(daemon: FakeAdbd) {
        val encoded = Base64.getDecoder().decode(daemon.publicKey.substringBefore(' '))
        assertEquals(524, encoded.size)
        val buffer = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, buffer.int)
        val n0inv = buffer.int
        val modulus = BigInteger(1, ByteArray(256).also { buffer.get(it) }.reversedArray())
        val rr = BigInteger(1, ByteArray(256).also { buffer.get(it) }.reversedArray())
        val exponent = BigInteger.valueOf(buffer.int.toLong())
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(modulus), rr)
        // n * n0inv = -1 mod 2^32
        assertEquals(-1, modulus.toInt() * n0inv)

        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
        val verifier = Signature.getInstance("NONEwithRSA")
        verifier.initVerify(publicKey)
        verifier.update(byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14))
        verifier.update(daemon.token)
        assertEquals(true, verifier.verify(daemon.signature))
    }

    @Test
    fun authorizesThenRunsACommand() {
        FakeAdbd(accept = true).use { daemon ->
            val output = AdbClient.connect(key, port = daemon.port).use { it.shell("echo ok") }
            assertEquals("Success\n", output)
            daemon.close()
            assertEquals("shell:echo ok", daemon.destination)
            verify(daemon)
        }
    }

    @Test
    fun streamsAFileInChunks() {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        FakeAdbd(accept = true).use { daemon ->
            AdbClient.connect(key, port = daemon.port).use {
                it.execute("exec:cmd package install -S ${data.size}", data.inputStream(), data.size.toLong())
            }
            daemon.close()
            assertArrayEquals(data, daemon.received)
        }
    }

    @Test
    fun refusedKeyIsReported() {
        FakeAdbd(accept = false).use { daemon ->
            assertThrows(AdbAuthException::class.java) { AdbClient.connect(key, port = daemon.port) }
        }
    }
}
