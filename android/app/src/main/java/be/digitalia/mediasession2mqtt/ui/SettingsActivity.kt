@file:Suppress("DEPRECATION")

package be.digitalia.mediasession2mqtt.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.preference.EditTextPreference
import android.preference.ListPreference
import android.preference.PreferenceActivity
import android.provider.Settings
import android.widget.Toast
import be.digitalia.mediasession2mqtt.BuildConfig
import be.digitalia.mediasession2mqtt.R
import be.digitalia.mediasession2mqtt.adb.AdbService
import be.digitalia.mediasession2mqtt.localapi.TlsIdentity
import be.digitalia.mediasession2mqtt.inject.appGraph
import be.digitalia.mediasession2mqtt.mediasession.CurrentMediaControllerDetector
import be.digitalia.mediasession2mqtt.mqtt.MQTTPublishClient
import be.digitalia.mediasession2mqtt.mqtt.testConnection
import be.digitalia.mediasession2mqtt.overlay.OverlayManager
import be.digitalia.mediasession2mqtt.service.KeyInterceptService
import be.digitalia.mediasession2mqtt.settings.PreferenceKeys
import be.digitalia.mediasession2mqtt.settings.SettingsProvider
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("ExportedPreferenceActivity")
class SettingsActivity : PreferenceActivity() {

    @Inject
    private lateinit var settingsProvider: SettingsProvider
    @Inject
    private lateinit var mqttClientFactory: MQTTPublishClient.Factory
    @Inject
    private lateinit var currentMediaControllerDetector: CurrentMediaControllerDetector
    @Inject
    private lateinit var overlayManager: OverlayManager
    @Inject
    private lateinit var adbService: AdbService

    @OptIn(ExperimentalCoroutinesApi::class)
    private val statusSummary: Flow<CharSequence> by lazy(LazyThreadSafetyMode.NONE) {
        currentMediaControllerDetector.isListening.flatMapLatest { isListening ->
            if (!isListening) {
                flowOf(getString(R.string.status_not_listening))
            } else {
                val listeningStatus = getString(R.string.status_listening)
                currentMediaControllerDetector.currentMediaController.map { mediaController ->
                    val currentSessionSummary = if (mediaController == null) {
                        getString(R.string.status_no_current_mediasession)
                    } else {
                        getString(
                            R.string.status_current_mediasession,
                            mediaController.packageName
                        )
                    }
                    listeningStatus + currentSessionSummary
                }
            }
        }.buffer(Channel.RENDEZVOUS)
    }

    private var currentCoroutineScope: CoroutineScope? = null

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        appGraph.inject(this)
        super.onCreate(savedInstanceState)

        addPreferencesFromResource(R.xml.settings)

        val unsetText = getString(R.string.unset)
        val clearTextFilter =
            { text: CharSequence? -> if (text.isNullOrEmpty()) unsetText else text }
        val passwordTextFilter =
            { text: CharSequence? -> if (text.isNullOrEmpty()) unsetText else String(CharArray(text.length) { '*' }) }

        setupListPreferenceSimpleSummaryProvider(PreferenceKeys.PROTOCOL_VERSION, clearTextFilter)
        setupEditTextPreferenceSimpleSummaryProvider(PreferenceKeys.HOSTNAME, clearTextFilter)
        setupEditTextPreferenceSimpleSummaryProvider(PreferenceKeys.PORT, clearTextFilter)
        setupEditTextPreferenceSimpleSummaryProvider(PreferenceKeys.USERNAME, clearTextFilter)
        setupEditTextPreferenceSimpleSummaryProvider(PreferenceKeys.PASSWORD, passwordTextFilter)

        setupListPreferenceSimpleSummaryProvider(PreferenceKeys.QOS_LEVEL, clearTextFilter)
        setupEditTextPreferenceSimpleSummaryProvider(PreferenceKeys.DEVICE_ID, clearTextFilter)

        setupEditTextPreferenceSimpleSummaryProvider(PreferenceKeys.LOCAL_API_PORT, clearTextFilter)
        setupLocalApiToken()
        setupOverlayPermission()
        setupKeyIntercept()
        setupAdb()

        setupConnectionTest()
        setupNotificationListenerLink()
        populateVersion()
    }

    private fun setupListPreferenceSimpleSummaryProvider(
        key: CharSequence,
        filter: (CharSequence?) -> CharSequence?
    ) {
        val preference = findPreference(key) as? ListPreference ?: return
        preference.summary = filter(preference.entry)
        preference.setOnPreferenceChangeListener { pref, newValue ->
            val listPreference = (pref as ListPreference)
            val valueIndex = listPreference.entryValues.indexOf(newValue).coerceAtLeast(0)
            pref.summary = listPreference.entries[valueIndex]
            true
        }
    }

    private fun setupEditTextPreferenceSimpleSummaryProvider(
        key: CharSequence,
        filter: (CharSequence?) -> CharSequence?
    ) {
        val preference = findPreference(key) as? EditTextPreference ?: return
        preference.summary = filter(preference.text)
        preference.setOnPreferenceChangeListener { pref, newValue ->
            pref.summary = filter(newValue as CharSequence?)
            true
        }
    }

    private fun setupLocalApiToken() {
        val tokenPreference = findPreference(PreferenceKeys.LOCAL_API_TOKEN) ?: return
        tokenPreference.summary = settingsProvider.localApiToken
        findPreference(PreferenceKeys.LOCAL_API_REGENERATE_TOKEN)?.setOnPreferenceClickListener {
            tokenPreference.summary = settingsProvider.regenerateLocalApiToken()
            Toast.makeText(this, R.string.local_api_token_regenerated, Toast.LENGTH_LONG).show()
            true
        }
    }

    private fun setupAdb() {
        findPreference(PreferenceKeys.ADB_CHECK)?.setOnPreferenceClickListener { preference ->
            preference.setSummary(R.string.adb_connecting)
            currentCoroutineScope?.launch {
                // Also gives the permissions which allow to repair the application after an update
                val result = adbService.repair()
                preference.setSummary(
                    when (result.error) {
                        null -> R.string.adb_connected
                        "adb_unauthorized" -> R.string.adb_unauthorized
                        else -> R.string.adb_unreachable
                    }
                )
            }
            true
        }
        findPreference(PreferenceKeys.MAINTENANCE)?.setOnPreferenceClickListener {
            if (adbService.maintenanceSecondsLeft > 0L) adbService.stopMaintenance() else adbService.startMaintenance()
            refreshMaintenanceSummary()
            true
        }
    }

    private fun refreshMaintenanceSummary() {
        val minutes = (adbService.maintenanceSecondsLeft + 59L) / 60L
        findPreference(PreferenceKeys.MAINTENANCE)?.summary =
            if (minutes > 0L) getString(R.string.maintenance_active, minutes) else getString(R.string.maintenance_inactive)
    }

    private fun setupFingerprint(coroutineScope: CoroutineScope) {
        coroutineScope.launch {
            val fingerprint = withContext(Dispatchers.IO) { TlsIdentity.load(filesDir).fingerprint }
            findPreference(PreferenceKeys.API_FINGERPRINT)?.summary = fingerprint
        }
    }

    private fun refreshKeyInterceptSummary() {
        findPreference(PreferenceKeys.KEY_INTERCEPT)?.setSummary(
            if (KeyInterceptService.isConnected) R.string.key_intercept_active else R.string.key_intercept_inactive
        )
    }

    private fun setupKeyIntercept() {
        findPreference(PreferenceKeys.KEY_INTERCEPT)?.setOnPreferenceClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.key_intercept_screen_not_found, Toast.LENGTH_LONG).show()
            }
            true
        }
    }

    private fun refreshOverlayPermissionSummary() {
        findPreference(PreferenceKeys.OVERLAY_PERMISSION)?.setSummary(
            if (overlayManager.canDrawOverlays()) R.string.overlay_permission_granted else R.string.overlay_permission_missing
        )
    }

    private fun setupOverlayPermission() {
        findPreference(PreferenceKeys.OVERLAY_PERMISSION)?.setOnPreferenceClickListener {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            try {
                startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                // Not available on every Android TV: the permission can be granted with ADB
                Toast.makeText(this, R.string.overlay_permission_screen_not_found, Toast.LENGTH_LONG).show()
            }
            true
        }
    }

    private fun setupConnectionTest() {
        findPreference(PreferenceKeys.TEST_CONNECTION)?.setOnPreferenceClickListener {
            currentCoroutineScope?.launch {
                val connectionSettings = settingsProvider.connectionSettings.first()

                val message = if (connectionSettings == null) {
                    getString(R.string.connection_test_invalid_settings)
                } else {
                    val client = mqttClientFactory.create(connectionSettings)
                    try {
                        client.testConnection()
                        getString(R.string.connection_test_success)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val errorMessage = e.message
                        if (errorMessage.isNullOrEmpty()) {
                            getString(R.string.connection_test_failure_generic)
                        } else {
                            getString(R.string.connection_test_failure_message, errorMessage)
                        }
                    }
                }

                Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_SHORT).show()
            }
            true
        }
    }

    private fun setupNotificationListenerLink() {
        findPreference(PreferenceKeys.OPEN_NOTIFICATION_LISTENER_SETTINGS)?.setOnPreferenceClickListener {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            try {
                startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    R.string.error_notification_listener_settings_activity_not_found,
                    Toast.LENGTH_LONG
                ).show()
            }
            true
        }
    }

    private fun populateVersion() {
        findPreference(PreferenceKeys.VERSION)?.summary = BuildConfig.VERSION_NAME
    }

    override fun onStart() {
        super.onStart()
        // Manual lifecycle management, because PreferenceActivity doesn't inherit from androidx.activity.ComponentActivity
        val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        currentCoroutineScope = coroutineScope

        setupStatus(coroutineScope)
        refreshOverlayPermissionSummary()
        refreshKeyInterceptSummary()
        refreshMaintenanceSummary()
        setupFingerprint(coroutineScope)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onStop() {
        currentCoroutineScope?.cancel()
        currentCoroutineScope = null
        super.onStop()
    }

    private fun setupStatus(coroutineScope: CoroutineScope) {
        val statusPreference = findPreference(PreferenceKeys.STATUS)
        coroutineScope.launch {
            statusSummary.collect {
                statusPreference.summary = it
            }
        }
    }
}
