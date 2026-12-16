package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSettingsValidatorTest {

    private val validSecret = "a".repeat(64)

    private fun validDraft() = BleSettingsDraft(
        connectionUnlockEnabled = true,
        proximityUnlockEnabled = true,
        proximityRssiThresholdDbm = "-70",
        bleSecretHex = validSecret
    )

    @Test
    fun enablingConnectionUnlockWithoutSecretIsRejected() {
        val result = BleSettingsValidator.validate(
            validDraft().copy(proximityUnlockEnabled = false, bleSecretHex = "")
        )
        assertFalse(result.isValid)
        assertNull(result.config)
        assertTrue(result.errors.containsKey(BleSettingsField.SECRET))
    }

    @Test
    fun enablingProximityUnlockWithoutSecretIsRejected() {
        val result = BleSettingsValidator.validate(
            validDraft().copy(connectionUnlockEnabled = false, bleSecretHex = "")
        )
        assertFalse(result.isValid)
        assertNull(result.config)
        assertTrue(result.errors.containsKey(BleSettingsField.SECRET))
    }

    @Test
    fun enablingWithMalformedSecretIsRejected() {
        val result = BleSettingsValidator.validate(
            validDraft().copy(bleSecretHex = "not-a-secret")
        )
        assertFalse(result.isValid)
        assertTrue(result.errors.containsKey(BleSettingsField.SECRET))
    }

    @Test
    fun bothTogglesOffWithoutSecretIsValid() {
        val result = BleSettingsValidator.validate(
            validDraft().copy(
                connectionUnlockEnabled = false,
                proximityUnlockEnabled = false,
                bleSecretHex = ""
            )
        )
        assertTrue(result.errors.toString(), result.isValid)
        val config = result.config!!
        assertFalse(config.connectionUnlockEnabled)
        assertFalse(config.proximityUnlockEnabled)
        assertEquals("", config.bleSecretHex)
    }

    @Test
    fun malformedSecretWithBothTogglesOffIsAWarningOnly() {
        val result = BleSettingsValidator.validate(
            validDraft().copy(
                connectionUnlockEnabled = false,
                proximityUnlockEnabled = false,
                bleSecretHex = "ZZZ"
            )
        )
        assertTrue(result.isValid)
        assertNotNull(result.config)
        assertTrue(result.warnings.containsKey(BleSettingsField.SECRET))
        assertEquals("zzz", result.config!!.bleSecretHex)
    }

    @Test
    fun validCombinationsProduceConfig() {
        val both = BleSettingsValidator.validate(validDraft())
        assertTrue(both.errors.toString(), both.isValid)
        assertTrue(both.config!!.connectionUnlockEnabled)
        assertTrue(both.config!!.proximityUnlockEnabled)
        assertEquals(validSecret, both.config!!.bleSecretHex)
        assertEquals(-70, both.config!!.proximityRssiThresholdDbm)

        val connectionOnly = BleSettingsValidator.validate(
            validDraft().copy(proximityUnlockEnabled = false)
        )
        assertTrue(connectionOnly.isValid)
        assertTrue(connectionOnly.config!!.connectionUnlockEnabled)
        assertFalse(connectionOnly.config!!.proximityUnlockEnabled)

        val proximityOnly = BleSettingsValidator.validate(
            validDraft().copy(connectionUnlockEnabled = false)
        )
        assertTrue(proximityOnly.isValid)
        assertFalse(proximityOnly.config!!.connectionUnlockEnabled)
        assertTrue(proximityOnly.config!!.proximityUnlockEnabled)
    }

    @Test
    fun rssiThresholdMustParseAndBeInRange() {
        assertRssiError("abc")
        assertRssiError("")
        assertRssiError("-91")
        assertRssiError("-49")
        assertRssiError("0")

        val low = BleSettingsValidator.validate(validDraft().copy(proximityRssiThresholdDbm = "-90"))
        assertTrue(low.isValid)
        assertEquals(-90, low.config!!.proximityRssiThresholdDbm)

        val high = BleSettingsValidator.validate(validDraft().copy(proximityRssiThresholdDbm = "-50"))
        assertTrue(high.isValid)
        assertEquals(-50, high.config!!.proximityRssiThresholdDbm)
    }

    @Test
    fun secretIsTrimmedAndLowercasedInConfig() {
        val result = BleSettingsValidator.validate(
            validDraft().copy(bleSecretHex = "  ${"AB".repeat(32)}  ")
        )
        assertTrue(result.isValid)
        assertEquals("ab".repeat(32), result.config!!.bleSecretHex)
    }

    @Test
    fun baseConfigKeepsPersistedProximityCounter() {
        val base = BleConfig().copy(lastProximityCounter = 77L)
        val result = BleSettingsValidator.validate(validDraft(), base)
        assertTrue(result.isValid)
        assertEquals(77L, result.config!!.lastProximityCounter)
    }

    private fun assertRssiError(text: String) {
        val result = BleSettingsValidator.validate(
            validDraft().copy(proximityRssiThresholdDbm = text)
        )
        assertFalse("expected RSSI error for '$text'", result.isValid)
        assertTrue(
            "expected RSSI error for '$text', got ${result.errors}",
            result.errors.containsKey(BleSettingsField.PROXIMITY_RSSI_THRESHOLD)
        )
        assertNull(result.config)
    }
}
