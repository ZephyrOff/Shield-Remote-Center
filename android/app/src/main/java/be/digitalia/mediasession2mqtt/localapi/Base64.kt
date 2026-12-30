package be.digitalia.mediasession2mqtt.localapi

private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

/** java.util.Base64 needs a newer Android version and android.util.Base64 is not available in unit tests. */
fun encodeBase64(data: ByteArray): String {
    val result = StringBuilder((data.size + 2) / 3 * 4)
    var i = 0
    while (i < data.size) {
        val count = minOf(3, data.size - i)
        var group = 0
        for (j in 0 until 3) {
            group = (group shl 8) or (if (j < count) data[i + j].toInt() and 0xff else 0)
        }
        for (j in 0 until 4) {
            result.append(if (j <= count) ALPHABET[(group shr (18 - 6 * j)) and 0x3f] else '=')
        }
        i += 3
    }
    return result.toString()
}
