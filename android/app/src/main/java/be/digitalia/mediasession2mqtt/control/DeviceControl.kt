package be.digitalia.mediasession2mqtt.control

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import org.json.JSONArray
import org.json.JSONObject

/** Applications, sounds and information about the device. Must be called from the main thread. */
@Inject
@SingleIn(AppScope::class)
class DeviceControl(private val context: Context) {
    private var player: ExoPlayer? = null
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    /** The applications of the launcher, sorted by name. */
    fun applications(): JSONArray {
        val manager = context.packageManager
        val apps = LinkedHashMap<String, String>()
        for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            for (info in manager.queryIntentActivities(intent, 0)) {
                val packageName = info.activityInfo.packageName
                if (packageName != context.packageName) {
                    apps.getOrPut(packageName) { info.loadLabel(manager).toString() }
                }
            }
        }
        val result = JSONArray()
        apps.entries.sortedBy { it.value.lowercase() }.forEach {
            result.put(JSONObject().put("id", it.key).put("name", it.value))
        }
        return result
    }

    /** Start an application, or open a link. @return null on success, or an error code */
    fun launch(packageName: String?, url: String?): String? {
        val manager = context.packageManager
        val intent = when {
            !url.isNullOrEmpty() -> Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                if (!packageName.isNullOrEmpty()) setPackage(packageName)
            }

            !packageName.isNullOrEmpty() ->
                manager.getLeanbackLaunchIntentForPackage(packageName)
                    ?: manager.getLaunchIntentForPackage(packageName)
                    ?: return "unknown_app"

            else -> return "invalid_message"
        }
        // Allowed from the background thanks to the permission to display over other applications
        return start(intent)
    }

    fun startScreensaver(): String? = start(
        Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName("com.android.systemui", "com.android.systemui.Somnambulator"))
    )

    private fun start(intent: Intent): String? = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (_: Exception) {
        "failed"
    }

    /** Play a sound or a speech, lowering the volume of the other applications meanwhile. */
    fun playSound(url: String): String? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return "invalid_message"
        stopSound()
        return try {
            val attributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build()
            val newPlayer = ExoPlayer.Builder(context).build()
            player = newPlayer
            newPlayer.setAudioAttributes(attributes, false)
            newPlayer.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) stopSound()
                }

                override fun onPlayerError(error: PlaybackException) {
                    stopSound()
                }
            })
            newPlayer.setMediaItem(MediaItem.fromUri(url))
            newPlayer.playWhenReady = true
            newPlayer.prepare()
            // The other applications lower their volume, they don't pause
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
            null
        } catch (_: Exception) {
            stopSound()
            "failed"
        }
    }

    fun stopSound() {
        val current = player ?: return
        player = null
        @Suppress("DEPRECATION")
        audioManager.abandonAudioFocus(focusListener)
        try {
            current.release()
        } catch (_: Exception) {
        }
    }

    fun information(): JSONObject {
        val json = JSONObject()
        json.put("model", Build.MODEL)
        json.put("manufacturer", Build.MANUFACTURER)
        json.put("android", Build.VERSION.RELEASE)
        val storage = StatFs(context.filesDir.path)
        json.put("storage_free", storage.availableBytes)
        json.put("storage_total", storage.totalBytes)
        val memory = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        json.put("memory_free", memory.availMem)
        json.put("memory_total", memory.totalMem)
        return json
    }
}
