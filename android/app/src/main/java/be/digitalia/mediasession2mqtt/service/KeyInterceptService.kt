package be.digitalia.mediasession2mqtt.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import be.digitalia.mediasession2mqtt.control.AccessibilityBridge
import be.digitalia.mediasession2mqtt.inject.appGraph
import be.digitalia.mediasession2mqtt.overlay.OverlayManager
import be.digitalia.mediasession2mqtt.settings.SettingsProvider
import dev.zacsweers.metro.Inject

/**
 * Receives the keys of the remote control before the application in the foreground, to operate the buttons of
 * the notifications and the keys chosen as triggers. While a client of the local API is connected, it also
 * reads the focused text field (live keyboard) and the name of the application in the foreground.
 */
class KeyInterceptService : AccessibilityService() {
    @Inject
    lateinit var overlayManager: OverlayManager
    @Inject
    lateinit var accessibilityBridge: AccessibilityBridge
    @Inject
    lateinit var settingsProvider: SettingsProvider

    override fun onCreate() {
        appGraph.inject(this)
        super.onCreate()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        accessibilityBridge.service = this
        // Remembered to enable the service again after an update of the application
        settingsProvider.isAccessibilityWanted = true
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val consumed = overlayManager.handleKeyEvent(event) || accessibilityBridge.handleKeyEvent(event)
        // Debug builds only: the logs of the release builds are removed
        Log.d(TAG, "key ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action} consumed=$consumed")
        return consumed
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.let { accessibilityBridge.onWindowChanged(it.toString()) }
        }
        accessibilityBridge.refreshKeyboard()
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isConnected = false
        accessibilityBridge.disconnected()
        return super.onUnbind(intent)
    }

    companion object {
        private const val TAG = "KeyInterceptService"

        @Volatile
        var isConnected = false
            private set
    }
}
