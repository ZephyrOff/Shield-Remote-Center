package be.digitalia.mediasession2mqtt.localapi

import android.util.Log
import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.DefaultSSLWebSocketServerFactory
import org.java_websocket.server.WebSocketServer
import org.json.JSONException
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext

/**
 * Minimal WebSocket server exposing the playback state to authenticated clients.
 *
 * Clients must connect to [PATH] on all interfaces and send the header "Authorization: Bearer <token>":
 * the handshake is refused otherwise. The token is never logged.
 *
 * [onCommand] is called from a network thread. It must answer through [sendResult].
 */
class LocalApiServer(
    port: Int,
    token: String,
    private val listener: Listener,
    sslContext: SSLContext? = null
) : WebSocketServer(InetSocketAddress(port)) {

    class CommandRequest(val id: Any?, val command: String, val positionInMillis: Long?)

    /** All the callbacks are called from a network thread and must answer through [sendResult]. */
    interface Listener {
        fun onCommand(client: WebSocket, request: CommandRequest)
        fun onNotify(client: WebSocket, id: Any?, message: JSONObject)
        fun onDismiss(client: WebSocket, id: Any?, kind: String?)

        /** Any other request. */
        fun onRequest(client: WebSocket, id: Any?, type: String, message: JSONObject)

        /** A client connected or left. */
        fun onClientsChanged(count: Int)

        /** A binary frame: 4 bytes big-endian notification id followed by an image. */
        fun onFrame(notificationId: Int, image: ByteArray)
    }

    private val expectedAuthorization = "Bearer $token".toByteArray(Charsets.UTF_8)

    /** The latest message of each type, sent to the clients which connect later. */
    private val latest = ConcurrentHashMap<String, String>()

    init {
        isReuseAddr = true
        if (sslContext != null) {
            setWebSocketFactory(DefaultSSLWebSocketServerFactory(sslContext))
        }
        // Detect dead connections (e.g. a client that went to sleep) with periodic pings
        connectionLostTimeout = CONNECTION_LOST_TIMEOUT_SECONDS
    }

    /** Remember the state for the clients which connect later and send it to the connected ones. */
    fun publishState(state: LocalApiState) = publish("state", state.toJson())

    /** Like [publishState] for the other kinds of information. */
    fun publish(type: String, json: JSONObject) = publish(type, json.put("type", type).toString())

    private fun publish(type: String, message: String) {
        latest[type] = message
        for (client in connections) {
            sendQuietly(client, message)
        }
    }

    fun sendResult(client: WebSocket, id: Any?, error: String?, data: Any? = null) {
        val json = JSONObject()
        json.put("id", id ?: JSONObject.NULL)
        json.put("type", "result")
        json.put("ok", error == null)
        if (error != null) {
            json.put("error", error)
        }
        if (data != null) {
            json.put("data", data)
        }
        sendQuietly(client, json.toString())
    }

    override fun onWebsocketHandshakeReceivedAsServer(
        conn: WebSocket,
        draft: Draft,
        request: ClientHandshake
    ): ServerHandshakeBuilder {
        val path = request.resourceDescriptor.substringBefore('?')
        // MessageDigest.isEqual runs in constant time
        val isAuthorized = path == PATH && MessageDigest.isEqual(
            expectedAuthorization,
            request.getFieldValue("Authorization").toByteArray(Charsets.UTF_8)
        )
        if (!isAuthorized) {
            throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "Unauthorized")
        }
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        latest.values.forEach { sendQuietly(conn, it) }
        listener.onClientsChanged(connections.size)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val json = try {
            JSONObject(message)
        } catch (_: JSONException) {
            sendResult(conn, null, "invalid_message")
            return
        }
        val id = json.opt("id").takeIf { it is Number || it is String }
        when (val type = json.optString("type")) {
            "command" -> {
                val command = json.optString("command")
                val position = if (json.has("position_ms")) json.optLong("position_ms", -1L) else null
                listener.onCommand(conn, CommandRequest(id, command, position))
            }

            "notify" -> listener.onNotify(conn, id, json)
            "dismiss" -> listener.onDismiss(conn, id, json.optString("kind").takeIf { it.isNotEmpty() })
            "" -> sendResult(conn, id, "invalid_message")
            else -> listener.onRequest(conn, id, type, json)
        }
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        if (message.remaining() <= 4) {
            return
        }
        val notificationId = message.int
        val image = ByteArray(message.remaining())
        message.get(image)
        listener.onFrame(notificationId, image)
    }

    /** Send an event (e.g. a button press) to all the connected clients. */
    fun publishEvent(event: JSONObject) {
        event.put("type", "event")
        val message = event.toString()
        for (client in connections) {
            sendQuietly(client, message)
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        listener.onClientsChanged(connections.count { it !== conn })
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w(TAG, "Local API error: ${ex.javaClass.simpleName}")
    }

    override fun onStart() {
        Log.i(TAG, "Local API listening on port $port")
    }

    private fun sendQuietly(client: WebSocket, message: String) {
        try {
            client.send(message)
        } catch (_: Exception) {
            // The client is gone: its close callback will clean up
        }
    }

    companion object {
        const val PATH = "/ws"
        private const val TAG = "LocalApiServer"
        private const val CONNECTION_LOST_TIMEOUT_SECONDS = 30
    }
}
