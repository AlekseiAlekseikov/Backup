package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Verifies the single-runner serialization fence under concurrent ON/OFF requests. */
class TtlRunnerConcurrencyTest {

    private class Store : TtlRunner.Store {
        @Volatile private var current: Boolean? = true
        private val generation = AtomicLong(0)
        @Volatile var applied: String = "pending"
            private set

        override fun desired(): Boolean? = current
        override fun intentGen(): Long = generation.get()
        override fun beginIntent(want: Boolean): Long {
            current = want
            return generation.incrementAndGet()
        }

        override fun markApplied(ok: Boolean, want: Boolean, gen: Long, current: Boolean, reason: String) {
            if (current) applied = Toggles45.appliedOutcome(want, ok)
        }
    }

    @Test
    fun concurrentIntentIsQueuedAndTransportNeverOverlaps() {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val calls = CopyOnWriteArrayList<Boolean>()
        val onEntered = CountDownLatch(1)
        val releaseOn = CountDownLatch(1)
        val store = Store()
        val runner = TtlRunner(
            transport = object : TtlRunner.Transport {
                override fun apply(want: Boolean): TtlRunner.Outcome {
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { old -> maxOf(old, now) }
                    calls += want
                    try {
                        if (want) {
                            onEntered.countDown()
                            check(releaseOn.await(3, TimeUnit.SECONDS)) { "test did not release ON" }
                        }
                        return TtlRunner.Outcome(confirmed = true)
                    } finally {
                        active.decrementAndGet()
                    }
                }
            },
            store = store,
            log = {},
            maxPasses = 2
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val on = pool.submit<TtlRunner.Result> { runner.request(true, "parallel_on") }
            assertTrue("ON reached the transport", onEntered.await(2, TimeUnit.SECONDS))
            val off = pool.submit<TtlRunner.Result> { runner.request(false, "parallel_off") }
            val queued = off.get(2, TimeUnit.SECONDS)
            assertEquals(TtlRunner.Request.QUEUED, queued.request)

            releaseOn.countDown()
            val first = on.get(5, TimeUnit.SECONDS)

            assertEquals("the running request drains to the newer OFF intent", false, first.want)
            assertTrue("the final OFF intent is confirmed", first.confirmed)
            assertEquals("the newer desired state is applied after ON exits", "off", store.applied)
            assertEquals("transport calls are sequential and ordered", listOf(true, false), calls)
            assertEquals("no overlapping transport calls", 1, maxActive.get())
            assertEquals("all queued work was drained", 0, runner.pendingWork())
        } finally {
            releaseOn.countDown()
            pool.shutdownNow()
        }
    }
}
