package com.olaha.service.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSettingsValidatorTest {

    private fun validDraft() = CompanionSettingsDraft(
        samplerEnabled = true,
        sampleIntervalMs = "5000",
        fullSnapshotEvery = "120",
        queueCapMb = "500",
        fsyncOnAppend = true,
        evictionAllowed = true,
        syncEnabled = true,
        relayHost = "relay.example.com",
        relayPort = "443",
        relayTls = true,
        phoneIdHex = "ffeeddccbbaa99887766554433221100",
        syncDeleteOnUnverifiedAck = false
    )

    @Test
    fun validDraftProducesConfig() {
        val result = CompanionSettingsValidator.validate(validDraft())

        assertTrue(result.errors.toString(), result.isValid)
        assertTrue(result.warnings.isEmpty())
        val config = result.config!!
        assertTrue(config.enabled)
        assertEquals(5_000L, config.sampleIntervalMs)
        assertEquals(120, config.fullSnapshotEvery)
        assertEquals(500L * 1024 * 1024, config.queueCapBytes)
        assertTrue(config.fsyncOnAppend)
        assertTrue(config.evictionAllowed)
        assertTrue(config.syncEnabled)
        assertEquals("relay.example.com", config.relayHost)
        assertEquals(443, config.relayPort)
        assertTrue(config.relayTls)
        assertEquals("ffeeddccbbaa99887766554433221100", config.phoneIdHex)
        assertFalse(config.syncDeleteOnUnverifiedAck)
    }

    @Test
    fun sampleIntervalMustBePositive() {
        assertError(
            CompanionSettingsField.SAMPLE_INTERVAL,
            validDraft().copy(sampleIntervalMs = "0")
        )
        assertError(
            CompanionSettingsField.SAMPLE_INTERVAL,
            validDraft().copy(sampleIntervalMs = "-5")
        )
    }

    @Test
    fun sampleIntervalMustBeNumericAndWithinBounds() {
        assertError(
            CompanionSettingsField.SAMPLE_INTERVAL,
            validDraft().copy(sampleIntervalMs = "abc")
        )
        assertError(
            CompanionSettingsField.SAMPLE_INTERVAL,
            validDraft().copy(sampleIntervalMs = "")
        )
        assertError(
            CompanionSettingsField.SAMPLE_INTERVAL,
            validDraft().copy(sampleIntervalMs = (CompanionConfig.MIN_SAMPLE_INTERVAL_MS - 1).toString())
        )
        assertError(
            CompanionSettingsField.SAMPLE_INTERVAL,
            validDraft().copy(sampleIntervalMs = (CompanionConfig.MAX_SAMPLE_INTERVAL_MS + 1).toString())
        )
    }

    @Test
    fun fullRefreshMayBeZeroButNotNegative() {
        val disabled = CompanionSettingsValidator.validate(validDraft().copy(fullSnapshotEvery = "0"))
        assertTrue(disabled.isValid)
        assertEquals(0, disabled.config!!.fullSnapshotEvery)

        assertError(
            CompanionSettingsField.FULL_SNAPSHOT_EVERY,
            validDraft().copy(fullSnapshotEvery = "-1")
        )
        assertError(
            CompanionSettingsField.FULL_SNAPSHOT_EVERY,
            validDraft().copy(fullSnapshotEvery = "many")
        )
    }

    @Test
    fun queueCapMustBePositiveAndConvertMegabytesToBytes() {
        val halfMeg = CompanionSettingsValidator.validate(validDraft().copy(queueCapMb = "0.5"))
        assertTrue(halfMeg.isValid)
        assertEquals(512L * 1024, halfMeg.config!!.queueCapBytes)

        assertError(CompanionSettingsField.QUEUE_CAP, validDraft().copy(queueCapMb = "0"))
        assertError(CompanionSettingsField.QUEUE_CAP, validDraft().copy(queueCapMb = "-1"))
        assertError(CompanionSettingsField.QUEUE_CAP, validDraft().copy(queueCapMb = "abc"))
        assertError(CompanionSettingsField.QUEUE_CAP, validDraft().copy(queueCapMb = "9000"))
    }

    @Test
    fun retentionDaysDefaultToSevenAndAreValidated() {
        assertEquals(7, CompanionSettingsValidator.validate(validDraft()).config!!.retentionDays)
        assertEquals(
            30,
            CompanionSettingsValidator.validate(
                validDraft().copy(retentionDays = "30")
            ).config!!.retentionDays
        )
        assertError(CompanionSettingsField.RETENTION, validDraft().copy(retentionDays = "0"))
        assertError(CompanionSettingsField.RETENTION, validDraft().copy(retentionDays = "-1"))
        assertError(CompanionSettingsField.RETENTION, validDraft().copy(retentionDays = "400"))
        assertError(CompanionSettingsField.RETENTION, validDraft().copy(retentionDays = "abc"))
        assertError(CompanionSettingsField.RETENTION, validDraft().copy(retentionDays = ""))
    }

    @Test
    fun relayHostIsRequiredWhenSyncIsEnabled() {
        assertError(
            CompanionSettingsField.RELAY_HOST,
            validDraft().copy(relayHost = "   ")
        )
        val syncOff = CompanionSettingsValidator.validate(
            validDraft().copy(syncEnabled = false, relayHost = "")
        )
        assertTrue(syncOff.isValid)
        assertEquals("", syncOff.config!!.relayHost)
    }

    @Test
    fun portMustBeInRangeWhenSyncIsEnabled() {
        assertError(CompanionSettingsField.RELAY_PORT, validDraft().copy(relayPort = "0"))
        assertError(CompanionSettingsField.RELAY_PORT, validDraft().copy(relayPort = "65536"))
        assertError(CompanionSettingsField.RELAY_PORT, validDraft().copy(relayPort = "abc"))
        assertError(CompanionSettingsField.RELAY_PORT, validDraft().copy(relayPort = ""))
    }

    @Test
    fun blankPortIsAllowedWhenSyncIsDisabled() {
        val result = CompanionSettingsValidator.validate(
            validDraft().copy(syncEnabled = false, relayPort = "")
        )
        assertTrue(result.errors.toString(), result.isValid)
        assertEquals(0, result.config!!.relayPort)
    }

    @Test
    fun portIsStillValidatedWhenSyncIsDisabledButTextIsPresent() {
        assertError(
            CompanionSettingsField.RELAY_PORT,
            validDraft().copy(syncEnabled = false, relayPort = "70000")
        )
    }

    @Test
    fun phoneIdAcceptsGroupedHexAndNormalizes() {
        val grouped = "FFEE DDCC:BBAA-9988 7766:5544-3322 1100"
        val result = CompanionSettingsValidator.validate(
            validDraft().copy(phoneIdHex = grouped)
        )
        assertTrue(result.errors.toString(), result.isValid)
        assertEquals("ffeeddccbbaa99887766554433221100", result.config!!.phoneIdHex)
    }

    @Test
    fun phoneIdRejectsWrongLength() {
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(phoneIdHex = "ffeeddccbbaa998877665544332211")
        )
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(phoneIdHex = "ffeeddccbbaa9988776655443322110011")
        )
    }

    @Test
    fun phoneIdRejectsNonHexCharacters() {
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(phoneIdHex = "ggggddccbbaa99887766554433221100")
        )
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(phoneIdHex = "not-hex")
        )
    }

    @Test
    fun phoneIdIsRequiredWhenSyncIsEnabled() {
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(phoneIdHex = "")
        )
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(phoneIdHex = "   ")
        )
    }

    @Test
    fun blankPhoneIdIsAllowedWhenSyncIsDisabled() {
        val result = CompanionSettingsValidator.validate(
            validDraft().copy(syncEnabled = false, phoneIdHex = "")
        )
        assertTrue(result.errors.toString(), result.isValid)
        assertEquals("", result.config!!.phoneIdHex)
        assertFalse(result.warnings.containsKey(CompanionSettingsField.PHONE_ID))
    }

    @Test
    fun syncWithPipelineDisabledIsAWarningOnly() {
        val result = CompanionSettingsValidator.validate(validDraft().copy(samplerEnabled = false))
        assertTrue(result.isValid)
        assertTrue(result.warnings.containsKey(CompanionSettingsField.SYNC))
        assertFalse(result.config!!.enabled)
        assertTrue(result.config!!.syncEnabled)
    }

    @Test
    fun baseConfigKeepsFieldsTheFormDoesNotEdit() {
        val base = CompanionConfig(
            syncBatchMaxRecords = 7,
            syncBatchMaxBytes = 8_192,
            syncPollIntervalMs = 1_234,
            phoneIdHex = "00112233445566778899aabbccddeeff"
        )
        val result = CompanionSettingsValidator.validate(
            validDraft().copy(phoneIdHex = base.phoneIdHex),
            base
        )
        assertTrue(result.isValid)
        val config = result.config!!
        assertEquals(7, config.syncBatchMaxRecords)
        assertEquals(8_192L, config.syncBatchMaxBytes)
        assertEquals(1_234L, config.syncPollIntervalMs)
        assertEquals(base.phoneIdHex, config.phoneIdHex)
    }

    @Test
    fun dangerousDeleteFlagIsPersistedOnlyWhenChecked() {
        val off = CompanionSettingsValidator.validate(validDraft())
        assertFalse(off.config!!.syncDeleteOnUnverifiedAck)

        val on = CompanionSettingsValidator.validate(
            validDraft().copy(syncDeleteOnUnverifiedAck = true)
        )
        assertTrue(on.config!!.syncDeleteOnUnverifiedAck)
    }

    @Test
    fun localSyncRequiresPhoneId() {
        assertError(
            CompanionSettingsField.PHONE_ID,
            validDraft().copy(syncEnabled = false, localSyncEnabled = true, phoneIdHex = "")
        )
    }

    @Test
    fun localSyncPortIsValidated() {
        assertError(
            CompanionSettingsField.LOCAL_SYNC_PORT,
            validDraft().copy(localSyncEnabled = true, localSyncPort = "0")
        )
        assertError(
            CompanionSettingsField.LOCAL_SYNC_PORT,
            validDraft().copy(localSyncEnabled = true, localSyncPort = "70000")
        )
        assertError(
            CompanionSettingsField.LOCAL_SYNC_PORT,
            validDraft().copy(localSyncEnabled = true, localSyncPort = "abc")
        )
        assertError(
            CompanionSettingsField.LOCAL_SYNC_PORT,
            validDraft().copy(localSyncEnabled = true, localSyncPort = "")
        )
    }

    @Test
    fun localSyncIsOffByDefaultAndPersistsWhenEnabled() {
        val off = CompanionSettingsValidator.validate(validDraft())
        assertTrue(off.isValid)
        assertFalse(off.config!!.localSyncEnabled)
        assertEquals(CompanionConfig.DEFAULT_LOCAL_SYNC_PORT, off.config!!.localSyncPort)

        val on = CompanionSettingsValidator.validate(
            validDraft().copy(localSyncEnabled = true, localSyncPort = "51000")
        )
        assertTrue(on.errors.toString(), on.isValid)
        assertTrue(on.config!!.localSyncEnabled)
        assertEquals(51_000, on.config!!.localSyncPort)
    }

    @Test
    fun liveTelemetryDefaultsToEnabledEveryTwoSeconds() {
        val config = CompanionSettingsValidator.validate(validDraft()).config!!
        assertTrue(config.liveTelemetryEnabled)
        assertEquals(CompanionConfig.DEFAULT_LIVE_INTERVAL_MS, config.liveIntervalMs)
        assertEquals(2_000L, CompanionConfig.DEFAULT_LIVE_INTERVAL_MS)

        val defaults = CompanionConfig()
        assertTrue(defaults.liveTelemetryEnabled)
        assertEquals(2_000L, defaults.liveIntervalMs)
    }

    @Test
    fun liveTelemetrySettingsPersistWhenEdited() {
        val result = CompanionSettingsValidator.validate(
            validDraft().copy(liveTelemetryEnabled = false, liveIntervalMs = "1500")
        )
        assertTrue(result.errors.toString(), result.isValid)
        assertFalse(result.config!!.liveTelemetryEnabled)
        assertEquals(1_500L, result.config!!.liveIntervalMs)
    }

    @Test
    fun liveIntervalMustBeWithinBounds() {
        assertEquals(
            CompanionConfig.MIN_LIVE_INTERVAL_MS,
            CompanionSettingsValidator.validate(
                validDraft().copy(liveIntervalMs = CompanionConfig.MIN_LIVE_INTERVAL_MS.toString())
            ).config!!.liveIntervalMs
        )
        assertEquals(
            CompanionConfig.MAX_LIVE_INTERVAL_MS,
            CompanionSettingsValidator.validate(
                validDraft().copy(liveIntervalMs = CompanionConfig.MAX_LIVE_INTERVAL_MS.toString())
            ).config!!.liveIntervalMs
        )

        assertError(
            CompanionSettingsField.LIVE_INTERVAL,
            validDraft().copy(liveIntervalMs = "abc")
        )
        assertError(
            CompanionSettingsField.LIVE_INTERVAL,
            validDraft().copy(liveIntervalMs = "")
        )
        assertError(
            CompanionSettingsField.LIVE_INTERVAL,
            validDraft().copy(liveIntervalMs = (CompanionConfig.MIN_LIVE_INTERVAL_MS - 1).toString())
        )
        assertError(
            CompanionSettingsField.LIVE_INTERVAL,
            validDraft().copy(liveIntervalMs = (CompanionConfig.MAX_LIVE_INTERVAL_MS + 1).toString())
        )
        assertError(
            CompanionSettingsField.LIVE_INTERVAL,
            validDraft().copy(liveIntervalMs = "0")
        )
    }

    @Test
    fun liveIntervalIsClampedWhenConfigIsSanitized() {
        assertEquals(
            CompanionConfig.MIN_LIVE_INTERVAL_MS,
            CompanionConfig(liveIntervalMs = 1L).sanitized().liveIntervalMs
        )
        assertEquals(
            CompanionConfig.MAX_LIVE_INTERVAL_MS,
            CompanionConfig(liveIntervalMs = 999_999L).sanitized().liveIntervalMs
        )
        assertEquals(500L, CompanionConfig.MIN_LIVE_INTERVAL_MS)
        assertEquals(30_000L, CompanionConfig.MAX_LIVE_INTERVAL_MS)
    }

    @Test
    fun invalidDraftHasNoConfig() {
        val result = CompanionSettingsValidator.validate(validDraft().copy(sampleIntervalMs = "0"))
        assertFalse(result.isValid)
        assertNull(result.config)
    }

    private fun assertError(field: CompanionSettingsField, draft: CompanionSettingsDraft) {
        val result = CompanionSettingsValidator.validate(draft)
        assertFalse("expected $field to be invalid", result.isValid)
        assertTrue(
            "expected an error for $field, got ${result.errors}",
            result.errors.containsKey(field)
        )
        assertNull(result.config)
    }
}
