package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleConfigTest {

    @Test
    fun defaultsAreOffEmptyAndMinus70() {
        val config = BleConfig()
        assertFalse(config.connectionUnlockEnabled)
        assertFalse(config.proximityUnlockEnabled)
        assertEquals("", config.bleSecretHex)
        assertEquals(-70, config.proximityRssiThresholdDbm)
        assertEquals(0L, config.lastProximityCounter)
        assertFalse(config.secretProvisioned)
        assertNull(config.secretBytes())
    }

    @Test
    fun sanitizedClampsRssiThreshold() {
        assertEquals(
            BleConfig.MIN_PROXIMITY_RSSI_THRESHOLD_DBM,
            BleConfig(proximityRssiThresholdDbm = -120).sanitized()
                .proximityRssiThresholdDbm
        )
        assertEquals(
            BleConfig.MAX_PROXIMITY_RSSI_THRESHOLD_DBM,
            BleConfig(proximityRssiThresholdDbm = 0).sanitized()
                .proximityRssiThresholdDbm
        )
        assertEquals(
            -75,
            BleConfig(proximityRssiThresholdDbm = -75).sanitized()
                .proximityRssiThresholdDbm
        )
    }

    @Test
    fun sanitizedTrimsAndLowercasesSecretAndClampsCounter() {
        val secretHex = "AB" + "cd".repeat(31)
        val config = BleConfig(
            bleSecretHex = "  $secretHex  ",
            lastProximityCounter = -5L
        ).sanitized()
        assertEquals(secretHex.lowercase(), config.bleSecretHex)
        assertEquals(0L, config.lastProximityCounter)
        assertTrue(config.secretProvisioned)
        assertEquals(32, config.secretBytes()!!.size)
    }

    @Test
    fun malformedSecretsAreNotProvisioned() {
        assertNull(BleConfig(bleSecretHex = "abcd").secretBytes())
        assertNull(BleConfig(bleSecretHex = "zz".repeat(32)).secretBytes())
        assertNull(BleConfig(bleSecretHex = "a".repeat(63)).secretBytes())
        assertFalse(BleConfig(bleSecretHex = "zz".repeat(32)).secretProvisioned)
    }

    @Test
    fun generatedSecretsAre32BytesOfHexAndUnique() {
        val first = BleSecrets.generateHex()
        val second = BleSecrets.generateHex()
        assertEquals(64, first.length)
        assertTrue(first.matches(Regex("^[0-9a-f]{64}$")))
        assertNotEquals(first, second)
        val bytes = BleConfig(bleSecretHex = first).secretBytes()
        assertNotNull(bytes)
        assertEquals(32, bytes!!.size)
    }
}
