package com.prompt.multiblecommunication

import java.nio.charset.StandardCharsets
import java.util.Locale

object Utils {

    val fileName = "characteristics.txt"

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    fun convertHexToAscci(hexValue: String): String {
        if (hexValue.isEmpty()) return ""
        val length = hexValue.length
        val output = StringBuilder(length / 2)
        var i = 0
        while (i + 1 < length) {
            val high = Character.digit(hexValue[i], 16)
            val low = Character.digit(hexValue[i + 1], 16)
            if (high >= 0 && low >= 0) {
                output.append(((high shl 4) or low).toChar())
            } else {
                break
            }
            i += 2
        }
        return output.toString()
    }

    fun byteToString(array: ByteArray): String {
        if (array.isEmpty()) return ""
        val result = CharArray(array.size * 2)
        for (i in array.indices) {
            val v = array[i].toInt() and 0xFF
            result[i * 2] = HEX_CHARS[v ushr 4]
            result[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(result)
    }

    /**
     * Converts raw BLE bytes directly to an ISO-8859-1 string without an intermediate
     * hex encoding/decoding pass. Produces output identical to convertHexToAscci(byteToString(array)).
     */
    fun bytesToAscii(array: ByteArray): String {
        if (array.isEmpty()) return ""
        return String(array, StandardCharsets.ISO_8859_1)
    }

    internal fun normalizeMac(address: String): String =
        address.trim().uppercase(Locale.US)
}
