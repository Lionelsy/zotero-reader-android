package io.github.lionelsy.zoteroreader.sync

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaintenanceGateTest {

    @Test
    fun sharedLeasesAreReferenceCountedAndIdempotentOnClose() {
        val gate = MaintenanceGate()
        val first = gate.tryAcquireShared()
        assertNotNull(first)
        val second = gate.tryAcquireShared()
        assertNotNull(second)
        assertEquals(2, gate.activeSharedCount)

        first!!.close()
        first.close()
        assertEquals(1, gate.activeSharedCount)
        second!!.close()
        assertEquals(0, gate.activeSharedCount)
        assertFalse(gate.isExclusiveHeld)
    }

    @Test
    fun exclusiveIsGrantedWhileSharedWorkExistsButRefusesNewSharedWork() {
        val gate = MaintenanceGate()
        val running = gate.tryAcquireShared()!!
        val exclusive = gate.tryAcquireExclusive()
        assertNotNull("maintenance must be able to stop existing shared owners", exclusive)
        assertTrue(gate.isExclusiveHeld)
        assertNull("no new shared work may enter during maintenance", gate.tryAcquireShared())
        assertEquals("existing lease stays counted until cancelled and joined", 1, gate.activeSharedCount)

        exclusive!!.close()
        exclusive.close()
        assertFalse(gate.isExclusiveHeld)
        val after = gate.tryAcquireShared()
        assertNotNull(after)
        after!!.close()
        running.close()
    }

    @Test
    fun onlyOneExclusiveLeaseCanBeHeldAtATime() {
        val gate = MaintenanceGate()
        val first = gate.tryAcquireExclusive()
        assertNotNull(first)
        assertNull(gate.tryAcquireExclusive())
        first!!.close()
        val second = gate.tryAcquireExclusive()
        assertNotNull(second)
        second!!.close()
    }

    @Test
    fun concurrentSharedRequestsCannotEnterOnceExclusiveIsHeld() {
        val gate = MaintenanceGate()
        val exclusive = gate.tryAcquireExclusive()!!
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val admitted = AtomicInteger()
        try {
            repeat(threads) {
                pool.execute {
                    ready.countDown()
                    go.await(5, TimeUnit.SECONDS)
                    val lease = gate.tryAcquireShared()
                    if (lease != null) {
                        admitted.incrementAndGet()
                        lease.close()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
            exclusive.close()
        }
        assertEquals(0, admitted.get())
        assertEquals(0, gate.activeSharedCount)
    }
}
