package be.digitalia.mediasession2mqtt.localapi

import android.content.Context
import android.graphics.Bitmap
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.util.Log
import be.digitalia.mediasession2mqtt.BuildConfig
import be.digitalia.mediasession2mqtt.adb.AdbService
import be.digitalia.mediasession2mqtt.control.AccessibilityBridge
import be.digitalia.mediasession2mqtt.control.DeviceControl
import be.digitalia.mediasession2mqtt.mediasession.CurrentMediaControllerDetector
import be.digitalia.mediasession2mqtt.mediasession.MediaCommand
import be.digitalia.mediasession2mqtt.mediasession.execute
import be.digitalia.mediasession2mqtt.mediasession.metadataFlow
import be.digitalia.mediasession2mqtt.mediasession.parseMediaCommand
import be.digitalia.mediasession2mqtt.mediasession.playbackStateFlow
import be.digitalia.mediasession2mqtt.mqttmediaplayer.MQTTPlaybackState
import be.digitalia.mediasession2mqtt.mqttmediaplayer.toMQTTPlaybackStateOrNull
import be.digitalia.mediasession2mqtt.overlay.OverlayKind
import be.digitalia.mediasession2mqtt.overlay.OverlayManager
import be.digitalia.mediasession2mqtt.overlay.parseOverlayRequest
import be.digitalia.mediasession2mqtt.settings.LocalApiSettings
import be.digitalia.mediasession2mqtt.settings.SettingsProvider
import be.digitalia.mediasession2mqtt.service.KeyInterceptService
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.java_websocket.WebSocket
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Runs the local WebSocket API while it is enabled in the settings.
 * Independent from the MQTT connection.
 */
@Inject
class LocalApiService(
    private val context: Context,
    private val currentMediaControllerDetector: CurrentMediaControllerDetector,
    private val settingsProvider: SettingsProvider,
    private val overlayManager: OverlayManager,
    private val accessibilityBridge: AccessibilityBridge,
    private val deviceControl: DeviceControl,
    private val adbService: AdbService
) {
    private var artwork: Bitmap? = null
    @OptIn(ExperimentalCoroutinesApi::class)
    private val stateFlow: Flow<LocalApiState> =
        currentMediaControllerDetector.currentMediaController.flatMapLatest { mediaController ->
            if (mediaController == null) {
                flowOf(LocalApiState.NO_SESSION)
            } else {
                // Transient states are ignored (null), like for the MQTT topics
                val playbackStates = mediaController.playbackStateFlow
                    .mapNotNull { playbackState ->
                        val mqttState = if (playbackState == null) {
                            MQTTPlaybackState.Idle
                        } else {
                            playbackState.toMQTTPlaybackStateOrNull()
                        }
                        mqttState?.let { playbackState to it }
                    }
                combine(playbackStates, mediaController.metadataFlow) { (playbackState, mqttState), metadata ->
                    artwork = metadata.artwork()
                    buildLocalApiState(
                        packageName = mediaController.packageName,
                        playbackState = playbackState,
                        mqttState = mqttState,
                        metadata = metadata,
                        elapsedRealtimeMillis = SystemClock.elapsedRealtime(),
                        nowEpochMillis = System.currentTimeMillis()
                    )
                }
            }
        }.distinctUntilChanged { old, new -> old.isEquivalentTo(new) }

    suspend fun run() {
        settingsProvider.localApiSettings.collectLatest { settings ->
            if (settings != null) {
                runServer(settings)
            }
        }
    }

    private suspend fun runServer(settings: LocalApiSettings) = coroutineScope {
        lateinit var server: LocalApiServer
        val identity = withContext(Dispatchers.IO) { TlsIdentity.load(context.filesDir) }
        // WebSocket callbacks run on network threads, MediaController and windows must be used from the main thread
        server = LocalApiServer(settings.port, settings.token, object : LocalApiServer.Listener {
            override fun onCommand(client: WebSocket, request: LocalApiServer.CommandRequest) {
                launch(Dispatchers.Main.immediate) {
                    server.sendResult(client, request.id, handleCommand(request))
                }
            }

            override fun onNotify(client: WebSocket, id: Any?, message: JSONObject) {
                launch(Dispatchers.Main.immediate) {
                    server.sendResult(client, id, handleNotify(message))
                }
            }

            override fun onDismiss(client: WebSocket, id: Any?, kind: String?) {
                launch(Dispatchers.Main.immediate) {
                    val overlayKind = OverlayKind.fromWireName(kind)
                    if (kind != null && overlayKind == null) {
                        server.sendResult(client, id, "invalid_message")
                    } else {
                        if (overlayKind == null) {
                            overlayManager.dismissAll("api")
                        } else {
                            overlayManager.clearQueue(overlayKind)
                            overlayManager.dismiss(overlayKind, "api")
                        }
                        server.sendResult(client, id, null)
                    }
                }
            }

            override fun onRequest(client: WebSocket, id: Any?, type: String, message: JSONObject) {
                launch(Dispatchers.Main.immediate) {
                    val (error, data) = handleRequest(type, message)
                    server.sendResult(client, id, error, data)
                    // Show the effect on the ADB status and on the maintenance mode without delay
                    if (type == "adb") publishDevice(server)
                }
            }

            override fun onClientsChanged(count: Int) {
                launch(Dispatchers.Main.immediate) {
                    accessibilityBridge.isClientConnected = { count > 0 }
                    accessibilityBridge.refreshKeyboard()
                    if (count == 0) accessibilityBridge.setTriggerKeys(emptyList())
                }
            }

            override fun onFrame(notificationId: Int, image: ByteArray) {
                launch(Dispatchers.Main.immediate) { overlayManager.updateFrame(notificationId, image) }
            }
        }, identity.createContext())
        overlayManager.eventListener = { event ->
            val json = JSONObject()
            json.put("event", event.type)
            json.put("notification_id", event.notificationId)
            event.buttonId?.let { json.put("button_id", it) }
            event.reason?.let { json.put("reason", it) }
            event.text?.let { json.put("text", it) }
            server.publishEvent(json)
        }
        accessibilityBridge.keyListener = { key, long ->
            server.publishEvent(
                JSONObject().put("event", "key").put("key", key).put("press", if (long) "long" else "short")
            )
        }
        server.start()
        val nsdRegistration = registerNetworkService(settings.port)
        try {
            launch(Dispatchers.Main.immediate) {
                accessibilityBridge.keyboard.collect {
                    server.publish(
                        "keyboard",
                        JSONObject().put("active", it.active).put("text", it.text)
                            .put("hint", it.hint).put("password", it.password)
                    )
                }
            }
            launch(Dispatchers.Main.immediate) {
                accessibilityBridge.foregroundApp.collect { publishDevice(server) }
            }
            launch(Dispatchers.Main.immediate) {
                while (true) {
                    delay(DEVICE_REFRESH_MILLIS)
                    publishDevice(server)
                }
            }
            stateFlow.collect { server.publishState(it) }
        } finally {
            overlayManager.eventListener = null
            accessibilityBridge.keyListener = null
            accessibilityBridge.isClientConnected = { false }
            accessibilityBridge.setTriggerKeys(emptyList())
            deviceControl.stopSound()
            overlayManager.dismissAll("api")
            withContext(NonCancellable + Dispatchers.IO) {
                nsdRegistration?.unregister()
                try {
                    server.stop(STOP_TIMEOUT_MILLIS)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun publishDevice(server: LocalApiServer) {
        val json = deviceControl.information()
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("foreground_app", accessibilityBridge.foregroundApp.value)
            .put("accessibility", KeyInterceptService.isConnected)
            .put("overlay", overlayManager.canDrawOverlays())
            .put("notification_listener", currentMediaControllerDetector.isListening.value)
            .put("adb", if (settingsProvider.isAdbEnabled) adbService.status else AdbService.STATUS_DISABLED)
            .put("maintenance_seconds", adbService.maintenanceSecondsLeft)
        server.publish("device", json)
    }

    /** @return the error code, or null on success, and the data of the answer */
    private suspend fun handleRequest(type: String, message: JSONObject): Pair<String?, Any?> {
        fun text(name: String) = message.optString(name)
        return when (type) {
            "apps" -> null to deviceControl.applications()
            "launch" -> deviceControl.launch(text("app_id"), text("url")) to null
            "screensaver" -> deviceControl.startScreensaver() to null
            "play_sound" -> deviceControl.playSound(text("url")) to null
            "keyboard_set" ->
                if (message.has("text")) accessibilityBridge.setText(text("text")) to null else "invalid_message" to null

            "keyboard_submit" -> accessibilityBridge.submit() to null
            "key_triggers" -> {
                val keys = message.optJSONArray("keys") ?: return "invalid_message" to null
                accessibilityBridge.setTriggerKeys(List(keys.length()) { keys.optString(it) })
                null to null
            }

            "artwork" -> {
                val bitmap = artwork ?: return "no_artwork" to null
                null to JSONObject().put("content_type", "image/jpeg").put("image", encodeArtwork(bitmap))
            }

            "adb" -> {
                val result = when (text("action")) {
                    "check" -> adbService.check()
                    "reboot" -> adbService.reboot()
                    "force_stop" -> adbService.forceStop(text("app_id"))
                    "repair" -> adbService.repair()
                    "shell" -> adbService.maintenanceShell(text("command"))
                    "install" -> adbService.maintenanceInstall(text("url"))
                    else -> AdbService.AdbResult("unknown_command")
                }
                result.error to result.output
            }

            else -> "invalid_message" to null
        }
    }

    private suspend fun encodeArtwork(bitmap: Bitmap): String = withContext(Dispatchers.Default) {
        val scale = minOf(1f, ARTWORK_SIZE / maxOf(bitmap.width, bitmap.height).toFloat())
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
        } else {
            bitmap
        }
        val output = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, output)
        encodeBase64(output.toByteArray())
    }

    /**
     * Display a notification over the running application.
     * @return null on success, or an error code
     */
    private fun handleNotify(message: JSONObject): String? {
        if (!settingsProvider.isOverlayEnabled) {
            return "overlay_disabled"
        }
        val request = parseOverlayRequest(message) ?: return "invalid_message"
        return overlayManager.show(request)
    }

    /**
     * Apply the command to the current session.
     * @return null on success, or an error code
     */
    private fun handleCommand(request: LocalApiServer.CommandRequest): String? {
        val mediaController = currentMediaControllerDetector.currentMediaController.value ?: return "no_session"
        val command: MediaCommand = if (request.command == "seek") {
            val position = request.positionInMillis
            if (position == null || position < 0L) return "invalid_position"
            MediaCommand.SeekTo(position)
        } else {
            parseMediaCommand(request.command) ?: return "unknown_command"
        }
        if (!mediaController.playbackState.supports(command)) {
            return "unsupported"
        }
        return try {
            mediaController.execute(command)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The target application may have released its session in the meantime
            "failed"
        }
    }

    private class NsdRegistration(
        private val nsdManager: NsdManager,
        private val listener: NsdManager.RegistrationListener
    ) {
        fun unregister() {
            try {
                nsdManager.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Announce the API on the local network (mDNS) to allow automatic discovery. Failures are not critical.
     */
    private fun registerNetworkService(port: Int): NsdRegistration? {
        return try {
            val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = NSD_SERVICE_NAME
                serviceType = NSD_SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {}
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS registration failed: $errorCode")
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            }
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
            NsdRegistration(nsdManager, listener)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS registration failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private companion object {
        private const val TAG = "LocalApiService"
        private const val STOP_TIMEOUT_MILLIS = 500
        private const val DEVICE_REFRESH_MILLIS = 30_000L
        private const val ARTWORK_SIZE = 512
        private const val NSD_SERVICE_TYPE = "_src._tcp."
        private const val NSD_SERVICE_NAME = "SRC"
    }
}
