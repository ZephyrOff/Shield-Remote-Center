package be.digitalia.mediasession2mqtt.adb

import be.digitalia.mediasession2mqtt.localapi.encodeBase64
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec

/** The RSA key identifying the application to the ADB daemon. */
class AdbKey(private val keyPair: KeyPair) {

    /** ADB signs the token as if it was a SHA-1 digest. */
    fun sign(token: ByteArray): ByteArray {
        val signature = Signature.getInstance("NONEwithRSA")
        signature.initSign(keyPair.private)
        signature.update(SHA1_DIGEST_INFO)
        signature.update(token)
        return signature.sign()
    }

    /** The public key in the format of Android's adb_keys file, followed by a name. */
    fun encodedPublicKey(): ByteArray {
        val publicKey = keyPair.public as RSAPublicKey
        val modulus = publicKey.modulus
        val word = BigInteger.ONE.shiftLeft(32)
        val n0inv = word - modulus.mod(word).modInverse(word)
        val rr = BigInteger.ONE.shiftLeft(KEY_BITS * 2).mod(modulus)
        val buffer = ByteBuffer.allocate(8 + KEY_BYTES * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(KEY_BYTES / 4)
        buffer.putInt(n0inv.toInt())
        buffer.put(modulus.toLittleEndian())
        buffer.put(rr.toLittleEndian())
        buffer.putInt(publicKey.publicExponent.toInt())
        return "${encodeBase64(buffer.array())} SRC@shield\u0000".toByteArray()
    }

    private fun BigInteger.toLittleEndian(): ByteArray {
        val bigEndian = toByteArray()
        val result = ByteArray(KEY_BYTES)
        for (i in 0 until minOf(bigEndian.size, KEY_BYTES)) {
            result[i] = bigEndian[bigEndian.size - 1 - i]
        }
        return result
    }

    companion object {
        private const val KEY_BITS = 2048
        private const val KEY_BYTES = KEY_BITS / 8
        private val SHA1_DIGEST_INFO = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )

        fun generate(): AdbKey {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(KEY_BITS)
            return AdbKey(generator.generateKeyPair())
        }

        /** Read the key stored in [file], creating it on first use. */
        fun load(file: File): AdbKey {
            if (file.exists()) {
                val factory = KeyFactory.getInstance("RSA")
                val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(file.readBytes())) as RSAPrivateCrtKey
                val publicKey = factory.generatePublic(RSAPublicKeySpec(privateKey.modulus, privateKey.publicExponent))
                return AdbKey(KeyPair(publicKey, privateKey))
            }
            return generate().also { file.writeBytes(it.keyPair.private.encoded) }
        }
    }
}
