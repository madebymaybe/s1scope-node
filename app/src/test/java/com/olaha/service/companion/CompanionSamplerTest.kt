package com.olaha.service.companion

import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleFieldId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSamplerTest {

    private class FakeSink : RecordSink {
        val payloads = mutableListOf<RecordPayload>()
        var nextSequence = 1L
        var resultOverride: ((Long) -> AppendResult)? = null
        var throwNext = 0

        override fun append(
            kind: RecordKind,
            payload: RecordPayload,
            wallClockMillis: Long,
            monotonicNanos: Long
        ): AppendResult {
            if (throwNext > 0) {
                throwNext--
                throw RuntimeException("sink exploded")
            }
            val sequence = nextSequence++
            payloads.add(payload)
            return resultOverride?.invoke(sequence) ?: AppendResult.Stored(sequence, 10)
        }

        override fun depth(): Long = payloads.size.toLong()

        fun lastSample(): RecordPayload.Sample = payloads.last() as RecordPayload.Sample
    }

    private val enabled = CompanionConfig(enabled = true, sampleIntervalMs = 250L)

    private fun sampler(
        snapshots: SnapshotStateStore,
        sink: FakeSink,
        config: () -> CompanionConfig = { enabled }
    ) = CompanionSampler(
        snapshots = snapshots,
        sink = sink,
        config = config,
        wallClock = { 1_700_000_000_000L },
        monotonicClock = { 42L }
    )

    @Test
    fun cachingIsEnabledByDefaultButSyncIsNot() {
        val config = CompanionConfig()
        assertTrue("caching should be the default", config.enabled)
        assertFalse("sync must stay off until configured", config.syncEnabled)
        assertEquals(CompanionConfig.DEFAULT_RETENTION_DAYS, config.retentionDays)
    }

    @Test
    fun disabledWhenConfiguredOff() {
        val sink = FakeSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val sampler = sampler(
                SnapshotStateStore(), sink,
                config = { CompanionConfig(enabled = false) }
            )
            assertFalse(sampler.start(scope))
            assertFalse(sampler.isRunning())
            assertTrue(sink.payloads.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    /**
     * Task 1: caching must not depend on connectivity. With relay sync off the
     * sampler still records.
     */
    @Test
    fun samplerRunsWithSyncDisabled() {
        val sink = FakeSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sampler = sampler(
                SnapshotStateStore(), sink,
                config = {
                    CompanionConfig(
                        enabled = true,
                        syncEnabled = false,
                        sampleIntervalMs = 10L
                    )
                }
            )
            assertTrue(sampler.start(scope))
            awaitUntil(5_000) { sink.payloads.size >= 2 }
            assertTrue(sampler.isRunning())
            sampler.stop()
            assertFalse(sampler.isRunning())
        } finally {
            scope.cancel()
        }
    }

    /** Even a half-configured relay never gates sampling: no phone is needed. */
    @Test
    fun samplerRunsWhileRelayIsUnconfigured() {
        val sink = FakeSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sampler = sampler(
                SnapshotStateStore(), sink,
                config = {
                    CompanionConfig(
                        enabled = true,
                        syncEnabled = true,
                        relayHost = "",
                        relayPort = 0,
                        phoneIdHex = "",
                        sampleIntervalMs = 10L
                    )
                }
            )
            assertTrue(sampler.start(scope))
            awaitUntil(5_000) { sink.payloads.size >= 2 }
            sampler.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun producesMonotonicSequences() {
        val sink = FakeSink()
        val snapshots = SnapshotStateStore()
        snapshots.publish { it.copy(batteryPercent = 50.0) }
        val sampler = sampler(snapshots, sink)

        val first = sampler.sampleOnce() as AppendResult.Stored
        val second = sampler.sampleOnce() as AppendResult.Stored
        val third = sampler.sampleOnce() as AppendResult.Stored

        assertEquals(1L, first.sequence)
        assertEquals(2L, second.sequence)
        assertEquals(3L, third.sequence)
        assertEquals(3L, sampler.status().lastSequence)
        assertEquals(3L, sampler.status().samplesStored)
        assertEquals(3L, sampler.status().queueDepth)
    }

    @Test
    fun deltaOmitsUnchangedFieldsAndResendsChanges() {
        val sink = FakeSink()
        val snapshots = SnapshotStateStore()
        snapshots.publish { it.copy(batteryPercent = 50.0) }
        val sampler = sampler(snapshots, sink)

        sampler.sampleOnce()
        assertTrue(sink.lastSample().fields.any { it.id == SampleFieldId.BATTERY_PERCENT })

        sampler.sampleOnce()
        assertTrue("unchanged sample should be a heartbeat", sink.lastSample().fields.isEmpty())

        snapshots.publish { it.copy(batteryPercent = 51.0) }
        sampler.sampleOnce()
        val changed = sink.lastSample().fields.single { it.id == SampleFieldId.BATTERY_PERCENT }
        assertEquals(FieldValue.F64(51.0), changed.value)
    }

    @Test
    fun disappearingValueIsSentAsNull() {
        val sink = FakeSink()
        val snapshots = SnapshotStateStore()
        snapshots.publish { it.copy(batteryPercent = 50.0) }
        val sampler = sampler(snapshots, sink)
        sampler.sampleOnce()

        snapshots.publish { it.copy(batteryPercent = null) }
        sampler.sampleOnce()
        val cleared = sink.lastSample().fields.single { it.id == SampleFieldId.BATTERY_PERCENT }
        assertEquals(FieldValue.Null, cleared.value)
    }

    @Test
    fun periodicFullRefreshResendsEverything() {
        val sink = FakeSink()
        val snapshots = SnapshotStateStore()
        snapshots.publish { it.copy(batteryPercent = 50.0) }
        val sampler = sampler(
            snapshots, sink,
            config = { enabled.copy(fullSnapshotEvery = 2) }
        )

        sampler.sampleOnce() // sample 0: full
        sampler.sampleOnce() // sample 1: delta, empty
        sampler.sampleOnce() // sample 2: full again
        assertTrue(sink.lastSample().fields.any { it.id == SampleFieldId.BATTERY_PERCENT })
    }

    @Test
    fun failedAppendDoesNotAdvanceDeltaBaseline() {
        val sink = FakeSink()
        val snapshots = SnapshotStateStore()
        snapshots.publish { it.copy(batteryPercent = 50.0) }
        val sampler = sampler(snapshots, sink)
        sampler.sampleOnce()

        snapshots.publish { it.copy(batteryPercent = 60.0) }
        sink.resultOverride = { AppendResult.Failed("disk full") }
        sampler.sampleOnce()
        assertEquals(1, sampler.status().samplesFailed)

        sink.resultOverride = null
        sampler.sampleOnce()
        val resent = sink.lastSample().fields.single { it.id == SampleFieldId.BATTERY_PERCENT }
        assertEquals(FieldValue.F64(60.0), resent.value)
        assertEquals(0, sampler.status().consecutiveFailures)
    }

    @Test
    fun droppedAppendDoesNotAdvanceDeltaBaseline() {
        val sink = FakeSink()
        val snapshots = SnapshotStateStore()
        snapshots.publish { it.copy(batteryPercent = 50.0) }
        val sampler = sampler(snapshots, sink)
        sampler.sampleOnce()

        snapshots.publish { it.copy(batteryPercent = 60.0) }
        sink.resultOverride = { AppendResult.Dropped(it) }
        sampler.sampleOnce()
        assertEquals(1, sampler.status().samplesDropped)

        sink.resultOverride = null
        sampler.sampleOnce()
        val resent = sink.lastSample().fields.single { it.id == SampleFieldId.BATTERY_PERCENT }
        assertEquals(FieldValue.F64(60.0), resent.value)
    }

    @Test
    fun sinkExceptionIsReportedNotThrown() {
        val sink = FakeSink()
        sink.throwNext = 1
        val sampler = sampler(SnapshotStateStore(), sink)
        val result = sampler.sampleOnce()
        assertTrue(result is AppendResult.Failed)
        assertEquals(1, sampler.status().samplesFailed)
        assertEquals(1, sampler.status().consecutiveFailures)
        assertEquals("sink exploded", sampler.status().lastError)
    }

    @Test
    fun loopKeepsRunningAfterFailuresAndStopsCleanly() {
        val sink = FakeSink()
        sink.throwNext = 1
        val snapshots = SnapshotStateStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sampler = sampler(
                snapshots, sink,
                config = { enabled.copy(sampleIntervalMs = 10L) }
            )
            assertTrue(sampler.start(scope))
            // One failure must not stop the loop: it keeps producing records.
            awaitUntil(10_000) { sink.payloads.size >= 3 }
            sampler.stop()
            assertFalse(sampler.isRunning())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startIsIdempotentWhileRunning() {
        val sink = FakeSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sampler = sampler(sink = sink, snapshots = SnapshotStateStore(),
                config = { enabled.copy(sampleIntervalMs = 50L) })
            assertTrue(sampler.start(scope))
            assertFalse(sampler.start(scope))
            sampler.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun statusStartsIdle() {
        val sampler = sampler(SnapshotStateStore(), FakeSink())
        val status = sampler.status()
        assertFalse(status.running)
        assertNull(status.lastSequence)
        assertNull(status.lastSampleWallClockMillis)
        assertEquals(0, status.samplesStored)
    }

    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met within $timeoutMs ms", condition())
    }
}
