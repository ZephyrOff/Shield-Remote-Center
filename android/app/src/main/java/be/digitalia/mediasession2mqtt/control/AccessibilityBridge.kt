package be.digitalia.mediasession2mqtt.control

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The text field which has the input focus on the TV. */
data class KeyboardState(
    val active: Boolean = false,
    val text: String = "",
    val hint: String = "",
    val password: Boolean = false
)

/**
 * What the accessibility service gives access to: the focused text field, the application in the foreground
 * and the keys of the remote control used as triggers. Nothing is read while no client is connected.
 * All the methods must be called from the main thread.
 */
@Inject
@SingleIn(AppScope::class)
class AccessibilityBridge {
    var service: AccessibilityService? = null

    private val _keyboard = MutableStateFlow(KeyboardState())
    val keyboard: StateFlow<KeyboardState> = _keyboard.asStateFlow()

    private val _foregroundApp = MutableStateFlow("")
    val foregroundApp: StateFlow<String> = _foregroundApp.asStateFlow()

    /** Whether somebody is listening. */
    var isClientConnected: () -> Boolean = { false }

    /** Called with the name of a trigger key and whether it was a long press. */
    var keyListener: ((key: String, long: Boolean) -> Unit)? = null

    private var triggerKeys: Set<Int> = emptySet()
    private val pressedKeys = HashSet<Int>()

    fun onWindowChanged(packageName: String) {
        val context = service ?: return
        val manager = context.packageManager
        // Only applications the user can start: not the system windows nor the keyboards
        if (manager.getLeanbackLaunchIntentForPackage(packageName) != null ||
            manager.getLaunchIntentForPackage(packageName) != null
        ) {
            _foregroundApp.value = packageName
        }
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        service?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    fun refreshKeyboard() {
        if (!isClientConnected()) {
            _keyboard.value = KeyboardState()
            return
        }
        val field = focusedField()
        _keyboard.value = if (field == null) {
            KeyboardState()
        } else {
            val showsHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && field.isShowingHintText
            val content = field.text?.toString().orEmpty()
            KeyboardState(
                active = true,
                // The content of the password fields is never sent
                text = if (field.isPassword || showsHint) "" else content,
                hint = if (showsHint) content else "",
                password = field.isPassword
            )
        }
    }

    /** Replace the content of the focused field. @return null on success, or an error code */
    fun setText(text: String): String? {
        val field = focusedField() ?: return "no_text_field"
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) null else "failed"
    }

    /** Validate the focused field, like the Enter key of a keyboard. */
    fun submit(): String? {
        val field = focusedField() ?: return "no_text_field"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "unsupported"
        val done = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return if (done) null else "failed"
    }

    fun setTriggerKeys(names: List<String>) {
        triggerKeys = names.map { KeyEvent.keyCodeFromString(it) }
            .filter { it != KeyEvent.KEYCODE_UNKNOWN && it !in RESERVED_KEYS }
            .toSet()
        pressedKeys.clear()
    }

    /** @return true if the key is a trigger and must not reach the application */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (code !in triggerKeys || !isClientConnected()) return false
            pressedKeys += code
            return true
        }
        // Only consume the release of a press which was consumed
        if (!pressedKeys.remove(code)) return false
        keyListener?.invoke(KeyEvent.keyCodeToString(code), event.eventTime - event.downTime >= LONG_PRESS_MILLIS)
        return true
    }

    fun disconnected() {
        service = null
        _keyboard.value = KeyboardState()
        _foregroundApp.value = ""
    }

    private companion object {
        private const val LONG_PRESS_MILLIS = 600L

        // Never captured: the TV would become unusable
        private val RESERVED_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER
        )
    }
}
