package be.digitalia.mediasession2mqtt

import be.digitalia.mediasession2mqtt.localapi.LocalApiServer
import be.digitalia.mediasession2mqtt.localapi.TlsIdentity
import be.digitalia.mediasession2mqtt.localapi.encodeBase64
import org.java_websocket.WebSocket
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.net.URI
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class LocalApiServerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Client(port: Int, token: String) :
        WebSocketClient(URI("wss://127.0.0.1:$port/ws"), mapOf("Authorization" to "Bearer $token")) {
        val messages = LinkedBlockingQueue<String>()
        var fingerprint = ""

        init {
            val trust = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    fingerprint = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                        .joinToString(":") { "%02X".format(it) }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            setSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory)
        }

        // The certificate has no host name: it is pinned instead
        override fun onSetSSLParameters(sslParameters: javax.net.ssl.SSLParameters) {}
        override fun onOpen(handshakedata: ServerHandshake) {}
        override fun onMessage(message: String) {
            messages.add(message)
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) {}
        override fun onError(ex: Exception) {}
        fun next() = JSONObject(messages.poll(5, TimeUnit.SECONDS)!!)
    }

    private val listener = object : LocalApiServer.Listener {
        lateinit var server: LocalApiServer
        override fun onCommand(client: WebSocket, request: LocalApiServer.CommandRequest) {}
        override fun onNotify(client: WebSocket, id: Any?, message: JSONObject) {}
        override fun onDismiss(client: WebSocket, id: Any?, kind: String?) {}
        override fun onRequest(client: WebSocket, id: Any?, type: String, message: JSONObject) {
            server.sendResult(client, id, null, type)
        }

        override fun onClientsChanged(count: Int) {}
        override fun onFrame(notificationId: Int, image: ByteArray) {}
    }

    @Test
    fun base64MatchesTheStandardEncoding() {
        for (size in 0..20) {
            val data = ByteArray(size) { (it * 37 - 90).toByte() }
            assertEquals(Base64.getEncoder().encodeToString(data), encodeBase64(data))
        }
    }

    @Test
    fun identityIsKeptAndSelfSigned() {
        val first = TlsIdentity.load(folder.root)
        first.certificate.verify(first.certificate.publicKey)
        first.certificate.checkValidity()
        assertEquals(first.fingerprint, TlsIdentity.load(folder.root).fingerprint)
    }

    @Test
    fun servesOverTlsToAuthorizedClientsOnly() {
        val identity = TlsIdentity.load(folder.root)
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalApiServer(port, "secret", listener, identity.createContext())
        listener.server = server
        server.publish("device", JSONObject().put("model", "test"))
        server.start()
        try {
            Thread.sleep(500)
            val client = Client(port, "secret")
            assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
            assertEquals(identity.fingerprint, client.fingerprint)
            // The latest information is sent on connection
            assertEquals("test", client.next().getString("model"))
            client.send("""{"id":1,"type":"apps"}""")
            val result = client.next()
            assertTrue(result.getBoolean("ok"))
            assertEquals("apps", result.getString("data"))
            client.closeBlocking()

            val intruder = Client(port, "wrong")
            assertFalse(intruder.connectBlocking(5, TimeUnit.SECONDS))
        } finally {
            server.stop(500)
        }
    }
}
