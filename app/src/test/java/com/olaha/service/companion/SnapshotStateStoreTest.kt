package com.olaha.service.companion

import com.olaha.service.StateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SnapshotStateStoreTest {

    @Test
    fun publishReplacesWholeVersionAndLeavesOldOnesUntouched() {
        val store = SnapshotStateStore()
        val first = store.snapshot()
        val second = store.publish { it.copy(batteryPercent = 50.0, speedKmh = 10.0) }
        assertNull(first.batteryPercent)
        assertEquals(50.0, second.batteryPercent!!, 0.0)
        assertEquals(second, store.snapshot())
    }

    @Test
    fun concurrentReadersNeverSeeTornMultiFieldValues() {
        val store = SnapshotStateStore()
        val start = CountDownLatch(1)
        val iterations = 20_000
        val writer = thread {
            start.await()
            for (i in 1..iterations) {
                // battery and speed are always published together as a pair.
                val value = i.toDouble()
                store.publish { it.copy(batteryPercent = value, speedKmh = value * 10) }
            }
        }
        val readers = (1..4).map {
            thread {
                start.await()
                repeat(iterations) {
                    val snapshot = store.snapshot()
                    val battery = snapshot.batteryPercent
                    if (battery != null) {
                        // The invariant only holds if both fields come from the
                        // same published version.
                        assertEquals(battery * 10, snapshot.speedKmh!!, 0.0)
                    }
                }
            }
        }
        start.countDown()
        writer.join(30_000)
        readers.forEach { it.join(30_000) }
        assertEquals(iterations.toDouble(), store.snapshot().batteryPercent!!, 0.0)
    }

    @Test
    fun captureCopiesSelectedStateFieldsCoherently() {
        val state = StateStore()
        state.speedKmh = 12.5
        state.batteryPercent = 42.0
        state.telemetryStatus = "active"
        state.vehicleState = "Eco"
        state.locked = true

        val store = SnapshotStateStore(monotonic = { 999L })
        val captured = store.captureFrom(state)

        assertEquals(999L, captured.capturedMonotonicNanos)
        assertEquals(12.5, captured.speedKmh!!, 0.0)
        assertEquals(42.0, captured.batteryPercent!!, 0.0)
        assertEquals("active", captured.telemetryStatus)
        assertEquals("Eco", captured.vehicleState)
        assertEquals(true, captured.locked)
        assertEquals(captured, store.snapshot())

        // Later CAN updates do not mutate the already captured immutable view.
        state.speedKmh = 99.0
        assertEquals(12.5, captured.speedKmh!!, 0.0)
        assertEquals(99.0, store.captureFrom(state).speedKmh!!, 0.0)
    }

    @Test
    fun concurrentCaptureAndReadStayConsistent() {
        val state = StateStore()
        val store = SnapshotStateStore()
        val start = CountDownLatch(1)
        val writer = thread {
            start.await()
            for (i in 1..5_000) {
                state.odometerKm = i.toDouble()
                store.captureFrom(state)
            }
        }
        val reader = thread {
            start.await()
            var last = 0.0
            repeat(5_000) {
                val value = store.snapshot().odometerKm ?: 0.0
                // Values only move forward: a torn read could go backwards.
                if (value < last) error("snapshot went backwards: $last -> $value")
                last = value
            }
        }
        start.countDown()
        writer.join(30_000)
        reader.join(30_000)
        assertEquals(5_000.0, store.snapshot().odometerKm!!, 0.0)
    }

    @Test
    fun concurrentPublishersDoNotLoseUpdates() {
        val store = SnapshotStateStore()
        val threads = 4
        val perThread = 1_000
        val start = CountDownLatch(1)
        val workers = (1..threads).map {
            thread {
                start.await()
                repeat(perThread) {
                    store.publish { it.copy(framesPerSecond = it.framesPerSecond + 1) }
                }
            }
        }
        start.countDown()
        workers.forEach { it.join(30_000) }
        assertEquals(threads * perThread, store.snapshot().framesPerSecond)
    }

    @Test
    fun emptySnapshotHasNoSignalValues() {
        val empty = SnapshotStateStore().snapshot()
        assertNull(empty.batteryPercent)
        assertNull(empty.speedKmh)
        assertEquals("disconnected", empty.telemetryStatus)
        assertEquals(0, empty.framesPerSecond)
    }

    @Test(timeout = 60_000)
    fun writesFromDifferentThreadsAreVisible() {
        val store = SnapshotStateStore()
        val done = CountDownLatch(1)
        thread {
            store.publish { it.copy(speedKmh = 33.0) }
            done.countDown()
        }
        done.await(10, TimeUnit.SECONDS)
        assertEquals(33.0, store.snapshot().speedKmh!!, 0.0)
    }
}
