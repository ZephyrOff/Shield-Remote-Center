package be.digitalia.mediasession2mqtt.adb

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import be.digitalia.mediasession2mqtt.service.KeyInterceptService
import be.digitalia.mediasession2mqtt.service.MediaSessionListenerService
import be.digitalia.mediasession2mqtt.settings.SettingsProvider
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The features which need ADB. Every command is run by the application itself on its own device:
 * nothing but the predefined actions can be requested, except while the maintenance mode is enabled
 * on the TV.
 */
@Inject
@SingleIn(AppScope::class)
class AdbService(
    private val context: Context,
    private val settingsProvider: SettingsProvider
) {
    class AdbResult(val error: String?, val output: String? = null)

    @Volatile
    var status: String = STATUS_UNKNOWN
        private set

    @Volatile
    private var maintenanceUntil = 0L

    private val key by lazy { AdbKey.load(File(context.filesDir, "adb_key")) }

    val maintenanceSecondsLeft: Long
        get() = ((maintenanceUntil - SystemClock.elapsedRealtime()) / 1000L).coerceAtLeast(0L)

    fun startMaintenance() {
        maintenanceUntil = SystemClock.elapsedRealtime() + MAINTENANCE_MILLIS
    }

    fun stopMaintenance() {
        maintenanceUntil = 0L
    }

    private suspend fun run(timeoutMillis: Int = 30_000, block: (AdbClient) -> String): AdbResult {
        if (!settingsProvider.isAdbEnabled) {
            status = STATUS_DISABLED
            return AdbResult("adb_disabled")
        }
        return withContext(Dispatchers.IO) {
            try {
                val output = AdbClient.connect(key, timeoutMillis = timeoutMillis).use(block)
                status = STATUS_CONNECTED
                AdbResult(null, output)
            } catch (_: AdbAuthException) {
                status = STATUS_UNAUTHORIZED
                AdbResult("adb_unauthorized")
            } catch (_: IOException) {
                status = STATUS_UNREACHABLE
                AdbResult("adb_unreachable")
            }
        }
    }

    /** Connect once: shows the authorization dialog of the device the first time. */
    suspend fun check(): AdbResult = run { it.shell("echo ok") }

    suspend fun reboot(): AdbResult = run {
        try {
            it.shell("reboot")
        } catch (_: IOException) {
            // The daemon stops before answering
            ""
        }
    }

    suspend fun forceStop(packageName: String): AdbResult {
        // The name is inserted in a shell command: only accept what a package name can contain
        if (!PACKAGE_NAME.matches(packageName) || packageName == context.packageName) {
            return AdbResult("invalid_message")
        }
        return run { it.shell("am force-stop $packageName") }
    }

    /** Give the application its permissions back, e.g. after an update. */
    suspend fun repair(): AdbResult {
        val packageName = context.packageName
        val listener = ComponentName(context, MediaSessionListenerService::class.java).flattenToString()
        val result = run {
            it.shell(
                "pm grant $packageName ${Manifest.permission.WRITE_SECURE_SETTINGS}; " +
                        "appops set $packageName SYSTEM_ALERT_WINDOW allow; " +
                        "cmd notification allow_listener $listener"
            )
        }
        if (result.error == null) {
            enableAccessibilityService()
        }
        return result
    }

    /**
     * Enable the accessibility service again. Android disables it when the application is updated.
     * Needs the permission granted by [repair].
     */
    fun enableAccessibilityService(): Boolean {
        if (context.checkPermission(Manifest.permission.WRITE_SECURE_SETTINGS, android.os.Process.myPid(), android.os.Process.myUid())
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val component = ComponentName(context, KeyInterceptService::class.java).flattenToString()
        val resolver = context.contentResolver
        val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val services = enabled.split(':').filter { it.isNotEmpty() }
        if (component !in services) {
            Settings.Secure.putString(
                resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (services + component).joinToString(":")
            )
        }
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        return true
    }

    suspend fun maintenanceShell(command: String): AdbResult {
        if (maintenanceSecondsLeft == 0L) return AdbResult("maintenance_disabled")
        if (command.isBlank()) return AdbResult("invalid_message")
        return run { it.shell(command) }
    }

    suspend fun maintenanceInstall(url: String): AdbResult {
        if (maintenanceSecondsLeft == 0L) return AdbResult("maintenance_disabled")
        if (!url.startsWith("http://") && !url.startsWith("https://")) return AdbResult("invalid_message")
        val apk = File(context.cacheDir, "install.apk")
        return try {
            withContext(Dispatchers.IO) { download(url, apk) }
            run(timeoutMillis = 180_000) { client ->
                apk.inputStream().use {
                    client.execute("exec:cmd package install -r -S ${apk.length()}", it, apk.length())
                }
            }.let { result ->
                if (result.error == null && result.output?.startsWith("Success") != true) {
                    AdbResult("install_failed", result.output)
                } else {
                    result
                }
            }
        } catch (_: IOException) {
            AdbResult("download_failed")
        } finally {
            apk.delete()
        }
    }

    private fun download(url: String, target: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP error")
            connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val STATUS_UNKNOWN = "unknown"
        const val STATUS_DISABLED = "disabled"
        const val STATUS_CONNECTED = "connected"
        const val STATUS_UNAUTHORIZED = "unauthorized"
        const val STATUS_UNREACHABLE = "unreachable"
        private const val MAINTENANCE_MILLIS = 10 * 60 * 1000L
        private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }
}
