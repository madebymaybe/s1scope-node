package com.olaha.service.companion

import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Periodically turns [SnapshotStateStore] snapshots into delta-encoded
 * [RecordKind.SAMPLE] records and hands them to a [RecordSink].
 *
 * Lifecycle: [start] launches a coroutine in the caller's scope. The service
 * scope already carries a `SupervisorJob`, so a failure here can never cancel
 * CAN collection or the Home Assistant server. On top of that every iteration
 * catches its own non-cancellation exceptions, so the loop fails soft and keeps
 * retrying. The sampler is disabled unless `CompanionConfig.enabled` is true.
 *
 * Connectivity independence: sampling is gated only by `enabled`. It never
 * looks at `syncEnabled`, the relay endpoint, or whether a phone is reachable -
 * records are cached durably first and synced later, whenever the phone shows
 * up.
 *
 * Threading: [sampleOnce] is serialized by an internal lock. [status] is safe
 * from any thread. Queue I/O happens on the coroutine's dispatcher (the
 * service's IO dispatcher), never on the CAN collector.
 */
class CompanionSampler(
    private val snapshots: SnapshotStateStore,
    private val sink: RecordSink,
    private val config: () -> CompanionConfig,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = System::nanoTime
) {
    data class Status(
        val running: Boolean = false,
        val lastSampleWallClockMillis: Long? = null,
        val lastSequence: Long? = null,
        val lastPayloadFields: Int = 0,
        val samplesStored: Long = 0,
        val samplesDropped: Long = 0,
        val samplesFailed: Long = 0,
        val consecutiveFailures: Int = 0,
        val lastError: String? = null,
        val queueDepth: Long = 0
    )

    private val stateLock = Any()
    private val lastEmitted = HashMap<Int, FieldValue>()
    private var sampleCount = 0L

    @Volatile
    private var status = Status()

    private var job: Job? = null

    /** @return true when a sampling coroutine was launched. */
    fun start(scope: CoroutineScope): Boolean {
        if (job?.isActive == true) return false
        if (!config().enabled) {
            status = status.copy(running = false)
            return false
        }
        job = scope.launch {
            status = status.copy(running = true)
            try {
                while (isActive) {
                    try {
                        sampleOnce()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        recordFailure(error.message ?: error.javaClass.simpleName)
                    }
                    delay(config().sampleIntervalMs)
                }
            } finally {
                status = status.copy(running = false)
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        status = status.copy(running = false)
    }

    fun isRunning(): Boolean = job?.isActive == true

    fun status(): Status = status.copy(queueDepth = sink.depth())

    /**
     * One sampling step. Public so tests can drive it deterministically.
     * Never throws for sink failures; sink exceptions are reported as failures.
     */
    fun sampleOnce(): AppendResult {
        val snapshot = snapshots.snapshot()
        val cfg = config()
        val wall = wallClock()
        synchronized(stateLock) {
            val current = SampleSignals.fields(snapshot)
            val fullRefresh =
                cfg.fullSnapshotEvery > 0 && sampleCount % cfg.fullSnapshotEvery == 0L
            val fields = SampleSignals.delta(current, lastEmitted, fullRefresh)
            val result = try {
                sink.append(
                    RecordKind.SAMPLE,
                    RecordPayload.Sample(fields),
                    wall,
                    monotonicClock()
                )
            } catch (error: Exception) {
                AppendResult.Failed(error.message ?: error.javaClass.simpleName)
            }
            sampleCount++
            when (result) {
                is AppendResult.Stored -> {
                    lastEmitted.clear()
                    lastEmitted.putAll(current)
                    status = status.copy(
                        lastSampleWallClockMillis = wall,
                        lastSequence = result.sequence,
                        lastPayloadFields = fields.size,
                        samplesStored = status.samplesStored + 1,
                        consecutiveFailures = 0,
                        lastError = null
                    )
                }
                is AppendResult.Dropped -> {
                    status = status.copy(
                        lastSampleWallClockMillis = wall,
                        lastSequence = result.sequence,
                        lastPayloadFields = fields.size,
                        samplesDropped = status.samplesDropped + 1
                    )
                }
                is AppendResult.Failed -> recordFailureLocked(result.reason)
            }
            return result
        }
    }

    private fun recordFailure(reason: String) {
        synchronized(stateLock) { recordFailureLocked(reason) }
    }

    private fun recordFailureLocked(reason: String) {
        status = status.copy(
            samplesFailed = status.samplesFailed + 1,
            consecutiveFailures = status.consecutiveFailures + 1,
            lastError = reason
        )
    }
}
