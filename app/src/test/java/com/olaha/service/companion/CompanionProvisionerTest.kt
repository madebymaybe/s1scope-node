package com.olaha.service.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionProvisionerTest {

    private val phoneId = "ffeeddccbbaa99887766554433221100"
    private val phoneKey = "11".repeat(32)
    private val relayKey = "22".repeat(32)

    private fun request(
        epoch: Int = 1,
        phoneIdHex: String = this.phoneId,
        phoneIdentityPublicKeyHex: String = this.phoneKey,
        relayPublicKeyHex: String = this.relayKey,
        relayHost: String = "relay.example.com",
        relayPort: Int = 443,
        relayTls: Boolean = true,
        syncEnabled: Boolean = true,
        localSyncEnabled: Boolean = true,
        envelopeV2Native: Boolean = false,
    ) = CompanionProvisionRequest(
        phoneIdHex = phoneIdHex,
        phoneIdentityPublicKeyHex = phoneIdentityPublicKeyHex,
        relayPublicKeyHex = relayPublicKeyHex,
        relayKeyEpoch = epoch,
        relayHost = relayHost,
        relayPort = relayPort,
        relayTls = relayTls,
        syncEnabled = syncEnabled,
        localSyncEnabled = localSyncEnabled,
        envelopeV2Native = envelopeV2Native,
    )

    @Test
    fun envelopeV2CapabilityFollowsTheProvisioningRequest() {
        val applied = CompanionProvisioner.applyTo(
            current(epoch = 0),
            request(epoch = 1, envelopeV2Native = true),
        )
        assertTrue(applied is CompanionProvisionOutcome.Applied)
        assertTrue((applied as CompanionProvisionOutcome.Applied).config.phoneEnvelopeV2)

        // An older phone (or Mobile <= 0.2.2, which cannot load libsodium on
        // Android) gets the legacy plaintext envelope.
        val legacy = CompanionProvisioner.applyTo(
            applied.config,
            request(epoch = 1, envelopeV2Native = false),
        )
        assertTrue(legacy is CompanionProvisionOutcome.Applied)
        assertTrue(!(legacy as CompanionProvisionOutcome.Applied).config.phoneEnvelopeV2)
    }

    private fun current(epoch: Int = 0) = CompanionConfig(
        syncEnabled = true,
        relayHost = "relay.example.com",
        relayPort = 443,
        relayTls = true,
        relayKeyEpoch = epoch
    )

    @Test
    fun validRequestAppliesKeysAndPreservesOtherSettings() {
        val outcome = CompanionProvisioner.applyTo(current(epoch = 0), request(epoch = 1))

        assertTrue(outcome is CompanionProvisionOutcome.Applied)
        val config = (outcome as CompanionProvisionOutcome.Applied).config
        assertEquals(phoneId, config.phoneIdHex)
        assertEquals(phoneKey, config.phoneIdentityPublicKeyHex)
        assertEquals(relayKey, config.relayPublicKeyHex)
        assertEquals(1, config.relayKeyEpoch)
        // Untouched settings survive provisioning.
        assertEquals("relay.example.com", config.relayHost)
        assertEquals(443, config.relayPort)
        assertTrue(config.relayTls)
        assertTrue(config.syncEnabled)
        assertTrue(config.localSyncEnabled)
    }

    @Test
    fun requestControlsRelayEndpointAndSyncFlags() {
        val base = CompanionConfig(
            syncEnabled = false,
            localSyncEnabled = false,
            relayHost = "",
            relayPort = 0,
            relayTls = false,
        )
        val outcome = CompanionProvisioner.applyTo(
            base,
            request(
                relayHost = "relay.example.com",
                relayPort = 443,
                relayTls = true,
                syncEnabled = true,
                localSyncEnabled = true,
            )
        )

        val config = (outcome as CompanionProvisionOutcome.Applied).config
        assertEquals("relay.example.com", config.relayHost)
        assertEquals(443, config.relayPort)
        assertTrue(config.relayTls)
        assertTrue(config.syncEnabled)
        assertTrue(config.localSyncEnabled)

        val localOnly = CompanionProvisioner.applyTo(
            base,
            request(syncEnabled = false, localSyncEnabled = true, relayHost = "", relayPort = 0)
        )
        val config2 = (localOnly as CompanionProvisionOutcome.Applied).config
        assertEquals("", config2.relayHost)
        assertEquals(0, config2.relayPort)
        assertTrue(!config2.syncEnabled)
        assertTrue(config2.localSyncEnabled)
    }

    @Test
    fun equalAndHigherEpochsApply() {
        assertTrue(
            CompanionProvisioner.applyTo(current(epoch = 2), request(epoch = 2))
                is CompanionProvisionOutcome.Applied
        )
        assertTrue(
            CompanionProvisioner.applyTo(current(epoch = 2), request(epoch = 3))
                is CompanionProvisionOutcome.Applied
        )
    }

    @Test
    fun olderEpochIsRejectedAsRollback() {
        val outcome = CompanionProvisioner.applyTo(current(epoch = 2), request(epoch = 1))
        assertTrue(outcome is CompanionProvisionOutcome.RollbackRejected)
    }

    @Test
    fun invalidFieldsAreRejectedByName() {
        fun invalidField(outcome: CompanionProvisionOutcome): String =
            (outcome as CompanionProvisionOutcome.Invalid).field

        assertEquals(
            "relay_key_epoch",
            invalidField(CompanionProvisioner.applyTo(current(), request(epoch = -1)))
        )
        assertEquals(
            "phone_id_hex",
            invalidField(
                CompanionProvisioner.applyTo(current(), request(phoneIdHex = "abcd"))
            )
        )
        assertEquals(
            "phone_identity_public_key_hex",
            invalidField(
                CompanionProvisioner.applyTo(
                    current(),
                    request(phoneIdentityPublicKeyHex = "zz".repeat(32))
                )
            )
        )
        assertEquals(
            "relay_public_key_hex",
            invalidField(
                CompanionProvisioner.applyTo(current(), request(relayPublicKeyHex = ""))
            )
        )
        assertEquals(
            "relay_host",
            invalidField(
                CompanionProvisioner.applyTo(current(), request(syncEnabled = true, relayHost = ""))
            )
        )
        assertEquals(
            "relay_host",
            invalidField(
                CompanionProvisioner.applyTo(current(), request(relayHost = "bad host"))
            )
        )
        assertEquals(
            "relay_port",
            invalidField(
                CompanionProvisioner.applyTo(current(), request(syncEnabled = true, relayPort = 0))
            )
        )
        assertEquals(
            "relay_port",
            invalidField(
                CompanionProvisioner.applyTo(current(), request(relayPort = 70000))
            )
        )
    }

    @Test
    fun uppercaseAndGroupedHexAreNormalized() {
        val outcome = CompanionProvisioner.applyTo(
            current(),
            request(
                epoch = 1,
                phoneIdHex = "FFEE-DDCC-BBAA-9988-7766-5544-3322-1100",
                phoneIdentityPublicKeyHex = phoneKey.uppercase(),
                relayPublicKeyHex = relayKey.uppercase()
            )
        )

        assertTrue(outcome is CompanionProvisionOutcome.Applied)
        val config = (outcome as CompanionProvisionOutcome.Applied).config
        assertEquals(phoneId, config.phoneIdHex)
        assertEquals(phoneKey, config.phoneIdentityPublicKeyHex)
        assertEquals(relayKey, config.relayPublicKeyHex)
    }
}
