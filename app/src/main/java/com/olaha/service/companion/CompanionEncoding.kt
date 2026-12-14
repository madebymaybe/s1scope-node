package com.olaha.service.companion

/**
 * Lower-case hex helpers used by the app's own config and state stores.
 *
 * The shared record-format code lives in the `protocol` module and carries its
 * own private hex handling; this helper stays local to the Android app.
 */
internal object CompanionEncoding {
    private const val HEX = "0123456789abcdef"

    fun toHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xff
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex string must have an even length" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val high = Character.digit(hex[i * 2], 16)
            val low = Character.digit(hex[i * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "invalid hex character at index ${i * 2}" }
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }
}
