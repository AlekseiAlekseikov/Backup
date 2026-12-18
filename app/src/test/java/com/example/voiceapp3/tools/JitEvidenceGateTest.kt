package com.example.voiceapp3.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JitEvidenceGateTest {

    @Before fun setUp() = JitEvidenceGate.resetForTest()
    @After fun tearDown() = JitEvidenceGate.resetForTest()

    @Test
    fun gateIsSingleFlightAndNonBlocking() {
        val ownerReady = CountDownLatch(1)
        val releaseOwner = CountDownLatch(1)
        val owner = Thread {
            assertTrue(JitEvidenceGate.tryAcquire("verify_property"))
            ownerReady.countDown()
            releaseOwner.await(5, TimeUnit.SECONDS)
            assertTrue(JitEvidenceGate.release("verify_property"))
        }
        owner.start()
        assertTrue(ownerReady.await(5, TimeUnit.SECONDS))

        assertTrue("contending evidence read is skipped instead of waiting",
            !JitEvidenceGate.tryAcquire("runtime_config:fact_retry"))
        assertTrue(JitEvidenceGate.isBusy())
        assertEquals("the busy phase is observable to the scheduler", "verify_property", JitEvidenceGate.currentOwner())
        assertFalse("a stale release cannot clear a different phase", JitEvidenceGate.release("jit_maps"))
        assertEquals("verify_property", JitEvidenceGate.currentOwner())
        releaseOwner.countDown()
        owner.join(5_000)
        assertFalse(JitEvidenceGate.isBusy())
        assertNull(JitEvidenceGate.currentOwner())
        assertTrue("a later read may acquire after release", JitEvidenceGate.tryAcquire("runtime_config:fact_retry"))
        assertTrue(JitEvidenceGate.release("runtime_config:fact_retry"))
    }
}
