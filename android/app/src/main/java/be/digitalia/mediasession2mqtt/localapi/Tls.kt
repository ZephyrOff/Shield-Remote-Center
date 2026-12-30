package be.digitalia.mediasession2mqtt.localapi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The self signed certificate of the local API. Clients can't verify it with an authority: they pin its
 * fingerprint, which the settings screen displays.
 */
class TlsIdentity(private val privateKey: PrivateKey, val certificate: X509Certificate) {

    val fingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString(":") { "%02X".format(it) }

    fun createContext(): SSLContext {
        val password = CharArray(0)
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        keyStore.load(null, null)
        keyStore.setKeyEntry("src", privateKey, password, arrayOf(certificate))
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagers.init(keyStore, password)
        return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
    }

    companion object {
        /** Read the identity stored in [directory], creating it on first use. */
        @Synchronized
        fun load(directory: File): TlsIdentity {
            val keyFile = File(directory, "api_key")
            val certificateFile = File(directory, "api_certificate")
            if (keyFile.exists() && certificateFile.exists()) {
                try {
                    val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    return TlsIdentity(key, parseCertificate(certificateFile.readBytes()))
                } catch (_: Exception) {
                    // Damaged files: create a new identity
                }
            }
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val keyPair = generator.generateKeyPair()
            val encoded = selfSignedCertificate(keyPair)
            keyFile.writeBytes(keyPair.private.encoded)
            certificateFile.writeBytes(encoded)
            return TlsIdentity(keyPair.private, parseCertificate(encoded))
        }

        private fun parseCertificate(encoded: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate

        /** DER encoding of a minimal X.509 certificate. */
        private fun selfSignedCertificate(keyPair: KeyPair): ByteArray {
            // ecdsa-with-SHA256, 1.2.840.10045.4.3.2
            val algorithm = sequence(der(0x06, byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)))
            // commonName = SRC
            val name = sequence(
                der(0x31, sequence(der(0x06, byteArrayOf(0x55, 0x04, 0x03)), der(0x0c, "SRC".toByteArray())))
            )
            val validity = sequence(der(0x17, "200101000000Z".toByteArray()), der(0x18, "20700101000000Z".toByteArray()))
            val serial = der(0x02, BigInteger(63, SecureRandom()).add(BigInteger.ONE).toByteArray())
            val version = der(0xa0, der(0x02, byteArrayOf(2)))
            val content = sequence(version, serial, algorithm, name, validity, name, keyPair.public.encoded)
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(keyPair.private)
                update(content)
                sign()
            }
            return sequence(content, algorithm, der(0x03, byteArrayOf(0) + signature))
        }

        private fun sequence(vararg parts: ByteArray): ByteArray {
            val content = ByteArrayOutputStream()
            parts.forEach { content.write(it) }
            return der(0x30, content.toByteArray())
        }

        private fun der(tag: Int, content: ByteArray): ByteArray {
            val result = ByteArrayOutputStream()
            result.write(tag)
            val length = content.size
            when {
                length < 0x80 -> result.write(length)
                length < 0x100 -> {
                    result.write(0x81)
                    result.write(length)
                }

                else -> {
                    result.write(0x82)
                    result.write(length shr 8)
                    result.write(length and 0xff)
                }
            }
            result.write(content)
            return result.toByteArray()
        }
    }
}
