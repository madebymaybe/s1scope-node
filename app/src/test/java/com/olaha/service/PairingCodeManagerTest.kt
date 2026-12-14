package com.olaha.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PairingCodeManagerTest {
    @Test
    fun currentCodeIsGeneratedAndPersistedOnce() {
        val store = FakePairingCodeStore()
        val manager = PairingCodeManager(store) { "123456" }

        assertEquals("123456", manager.currentCode())
        assertEquals("123456", manager.currentCode())

        assertEquals(listOf("123456"), store.writes)
        assertFalse(store.legacyUsed)
    }

    @Test
    fun currentCodeKeepsAnExistingCode() {
        val store = FakePairingCodeStore(code = "654321")
        val manager = PairingCodeManager(store) {
            fail("must not generate while a code exists")
            "000000"
        }

        assertEquals("654321", manager.currentCode())
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun legacyUsedCodeIsRotatedOnFirstRead() {
        val store = FakePairingCodeStore(code = "111111", legacyUsed = true)
        val manager = PairingCodeManager(store) { "222222" }

        assertEquals("222222", manager.currentCode())

        assertEquals("222222", store.code)
        assertFalse(store.legacyUsed)
        assertEquals(listOf("222222"), store.writes)
    }

    @Test
    fun consumeRotatesInOneWrite() {
        val store = FakePairingCodeStore(code = "111111")
        val manager = PairingCodeManager(store) { "222222" }

        assertEquals("222222", manager.consume())

        assertEquals("222222", store.code)
        // One record containing the replacement: no window with a dead old code.
        assertEquals(listOf("222222"), store.writes)
    }

    @Test
    fun consumeAvoidsRepeatingTheInvalidatedCode() {
        val store = FakePairingCodeStore(code = "111111")
        val codes = listOf("111111", "222222").iterator()
        val manager = PairingCodeManager(store) { codes.next() }

        assertEquals("222222", manager.consume())
    }

    @Test
    fun exhaustedRepeatAvoidanceStillRotates() {
        val store = FakePairingCodeStore(code = "111111")
        val manager = PairingCodeManager(store) { "111111" }

        assertEquals("111112", manager.consume())
        assertEquals("111112", store.code)
    }

    @Test
    fun rotatedCodeIsVisibleToTheNextManager() {
        val store = FakePairingCodeStore(code = "111111")
        PairingCodeManager(store) { "222222" }.consume()

        val next = PairingCodeManager(store) {
            fail("rotated code must already be persisted")
            "000000"
        }
        assertEquals("222222", next.currentCode())
    }

    @Test
    fun failedWriteIsReportedByConsume() {
        val store = FakePairingCodeStore(code = "111111", failWrites = true)
        val manager = PairingCodeManager(store) { "222222" }

        assertNull(manager.consume())

        assertEquals("111111", store.code)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun failedWriteIsReportedOnFirstUse() {
        val store = FakePairingCodeStore(failWrites = true)
        val manager = PairingCodeManager(store) { "222222" }

        assertNull(manager.currentCode())
        assertNull(store.code)
    }

    @Test
    fun defaultGeneratorProducesSixDigitNumericCode() {
        val code = PairingCodeManager(FakePairingCodeStore()).currentCode()

        assertNotNull(code)
        val value = code!!
        assertEquals(6, value.length)
        assertTrue(value.all { it in '0'..'9' })
        assertTrue(value.toInt() in 100000..999999)
    }

    @Test
    fun concurrentConsumeAndCurrentCodeStayConsistent() {
        val store = FakePairingCodeStore(code = "111111")
        val counter = AtomicInteger(200000)
        val manager = PairingCodeManager(store) { counter.incrementAndGet().toString() }
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = (1..20).map { index ->
                pool.submit(Callable {
                    start.await()
                    if (index % 2 == 0) manager.consume() else manager.currentCode()
                })
            }
            start.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertTrue("every operation must persist", results.all { it != null })
            // The in-memory store and the manager agree after the race.
            assertEquals(store.code, manager.currentCode())
            assertEquals(store.code, manager.currentCode())
        } finally {
            pool.shutdownNow()
        }
    }
}
