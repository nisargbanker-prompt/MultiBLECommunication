package com.prompt.multiblecommunication

import com.prompt.multiblecommunication.PromptUtils.to2ByteArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class UtilsTest {

    @Test
    fun byteToStringEncodesAllByteValues() {
        val bytes = byteArrayOf(0x00, 0x0A, 0x41, 0x7F, 0x80.toByte(), 0xFF.toByte())
        assertEquals("000a417f80ff", Utils.byteToString(bytes))
        assertEquals("", Utils.byteToString(ByteArray(0)))
    }

    @Test
    fun bytesToAsciiMatchesLegacyHexRoundTrip() {
        val sample = ByteArray(256) { it.toByte() }
        val legacyResult = Utils.convertHexToAscci(Utils.byteToString(sample))
        val fastResult = Utils.bytesToAscii(sample)
        assertEquals(legacyResult, fastResult)
    }

    @Test
    fun convertHexToAsciiHandlesEdgeCasesSafely() {
        assertEquals("Hello", Utils.convertHexToAscci("48656c6c6f"))
        assertEquals("", Utils.convertHexToAscci(""))
        // Odd length should decode complete byte pairs without throwing
        assertEquals("AB", Utils.convertHexToAscci("4142F"))
        // Invalid hex should not throw
        assertEquals("A", Utils.convertHexToAscci("41ZZ42"))
    }

    @Test
    fun normalizeMacTrimsAndUppercases() {
        assertEquals("E4:B3:23:0D:C3:E9", Utils.normalizeMac("  e4:b3:23:0d:c3:e9 "))
    }

    @Test
    fun intTo2ByteArrayEncodesLittleEndian() {
        assertArrayEquals(byteArrayOf(0x34, 0x12), 0x1234.to2ByteArray())
        assertArrayEquals(byteArrayOf(0x00, 0x00), 0.to2ByteArray())
    }
}
