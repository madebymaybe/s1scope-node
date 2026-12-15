package com.olaha.service.companion

import com.olaha.protocol.DevEnvelope
import com.olaha.sync.v1.BatchKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SyncStateStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scooterHex = "000102030405060708090a0b0c0d0e0f"
    private val phoneHex = "ffeeddccbbaa99887766554433221100"

    private fun directory(): File = File(folder.root, "sync-${System.nanoTime()}")

    private fun pending(
        batchId: ByteArray = ByteArray(16) { it.toByte() },
        first: Long = 10,
        last: Long = 12,
        ciphertext: ByteArray = byteArrayOf(1, 2, 3, 4, 5)
    ) = SyncStateStore.PendingBatch(
        batchId = batchId,
        firstSequence = first,
        lastSequence = last,
        kind = BatchKind.BATCH_KIND_TELEMETRY,
        envelopeVersion = DevEnvelope.VERSION,
        recordCount = 3,
        ciphertext = ciphertext
    )

    @Test
    fun startsEmpty() {
        val store = SyncStateStore(directory(), scooterHex, phoneHex)
        assertEquals(0L, store.uploadedThrough)
        assertEquals(0L, store.ackedThrough)
        assertNull(store.pending())
    }

    @Test
    fun pendingBatchSurvivesRestartByteForByte() {
        val directory = directory()
        val batch = pending()
        SyncStateStore(directory, scooterHex, phoneHex).savePending(batch)

        val reloaded = SyncStateStore(directory, scooterHex, phoneHex).pending()!!
        assertArrayEquals(batch.batchId, reloaded.batchId)
        assertArrayEquals(batch.ciphertext, reloaded.ciphertext)
        assertEquals(batch.firstSequence, reloaded.firstSequence)
        assertEquals(batch.lastSequence, reloaded.lastSequence)
        assertEquals(batch.kind, reloaded.kind)
        assertEquals(batch.envelopeVersion, reloaded.envelopeVersion)
        assertEquals(batch.recordCount, reloaded.recordCount)
    }

    @Test
    fun markUploadedClearsPendingAndKeepsCounterMonotonic() {
        val directory = directory()
        val store = SyncStateStore(directory, scooterHex, phoneHex)
        store.savePending(pending(last = 12))
        store.markUploaded(12)
        assertEquals(12L, store.uploadedThrough)
        assertNull(store.pending())

        store.markUploaded(5)
        assertEquals(12L, store.uploadedThrough)
        assertEquals(12L, SyncStateStore(directory, scooterHex, phoneHex).uploadedThrough)
    }

    @Test
    fun markAckedNeverMovesBackwards() {
        val directory = directory()
        val store = SyncStateStore(directory, scooterHex, phoneHex)
        store.markAcked(20)
        store.markAcked(10)
        assertEquals(20L, store.ackedThrough)
        assertEquals(20L, SyncStateStore(directory, scooterHex, phoneHex).ackedThrough)
    }

    @Test
    fun lastSyncTimesSurviveRestart() {
        val directory = directory()
        SyncStateStore(directory, scooterHex, phoneHex).apply {
            markUploaded(12, atMillis = 1_111L)
            markAcked(10, atMillis = 2_222L)
        }
        val reloaded = SyncStateStore(directory, scooterHex, phoneHex)
        assertEquals(1_111L, reloaded.lastUploadedAtMillis)
        assertEquals(2_222L, reloaded.lastAckedAtMillis)
    }

    @Test
    fun differentPhoneResetsProgress() {
        val directory = directory()
        SyncStateStore(directory, scooterHex, phoneHex).apply {
            markUploaded(30)
            markAcked(25)
            savePending(pending(first = 31, last = 33))
        }

        val other = SyncStateStore(directory, scooterHex, "00112233445566778899aabbccddeeff")
        assertEquals(0L, other.uploadedThrough)
        assertEquals(0L, other.ackedThrough)
        assertNull(other.pending())
    }

    @Test
    fun corruptMetadataFallsBackToEmptyState() {
        val directory = directory()
        directory.mkdirs()
        File(directory, "sync-state.properties").writeText("not a properties file \u0000")
        val store = SyncStateStore(directory, scooterHex, phoneHex)
        assertEquals(0L, store.uploadedThrough)
        assertNull(store.pending())
    }

    @Test
    fun missingCiphertextDropsPendingBatch() {
        val directory = directory()
        SyncStateStore(directory, scooterHex, phoneHex).savePending(pending())
        File(directory, "pending-batch.bin").delete()

        assertNull(SyncStateStore(directory, scooterHex, phoneHex).pending())
    }
}
