package com.example.voiceapp3.tools

import org.junit.After
import org.junit.Assert.assertFalse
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
            assertTrue(JitEvidenceGate.tryAcquire())
            ownerReady.countDown()
            releaseOwner.await(5, TimeUnit.SECONDS)
            JitEvidenceGate.release()
        }
        owner.start()
        assertTrue(ownerReady.await(5, TimeUnit.SECONDS))

        assertTrue("contending evidence read is skipped instead of waiting", !JitEvidenceGate.tryAcquire())
        assertTrue(JitEvidenceGate.isBusy())
        releaseOwner.countDown()
        owner.join(5_000)
        assertFalse(JitEvidenceGate.isBusy())
        assertTrue("a later read may acquire after release", JitEvidenceGate.tryAcquire())
        JitEvidenceGate.release()
    }
}
