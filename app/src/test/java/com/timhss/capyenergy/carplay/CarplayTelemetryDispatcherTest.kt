package com.timhss.capyenergy.carplay

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarplayTelemetryDispatcherTest {
    @Test
    fun dispatchAddsCorrelationAndMonotonicQueueTiming() {
        val sink = RecordingSink()
        CarplayTelemetryDispatcher(sink, queueCapacity = 4).use { dispatcher ->
            assertTrue(
                dispatcher.submit(
                    CarplayTelemetryLevel.INFO,
                    "CarplaySurface",
                    "CARPLAY_CONNECT state=connected session_id=9 connection_id=2",
                    sourceThread = "Main/Looper",
                ),
            )
            assertTrue(dispatcher.awaitIdle())

            val event = sink.events.single()
            assertEquals("Main/Looper", event.sourceThread)
            assertTrue(event.enqueuedAtNanos > 0L)
            assertTrue(event.message.contains("carplay_event_id=1"))
            assertTrue(event.message.contains("source=voiceapp3.carplay"))
            assertTrue(event.message.contains("queue_enqueued_monotonic_ns=${event.enqueuedAtNanos}"))
            assertTrue(event.message.contains("dispatch_monotonic_ns="))
            assertTrue(event.message.contains("source_thread=MainLooper"))
            assertTrue(event.message.contains("log_queue_delay_ms="))
            assertTrue(event.message.contains("log_queue_depth="))
        }
    }

    @Test
    fun producerSubmissionDoesNotWaitForFileSink() {
        val sinkStarted = CountDownLatch(1)
        val releaseSink = CountDownLatch(1)
        val sink = CarplayTelemetrySink { event ->
            sinkStarted.countDown()
            releaseSink.await(3, TimeUnit.SECONDS)
            CarplayTelemetryWriteResult(mainWritten = true, verboseWritten = true)
        }
        val dispatcher = CarplayTelemetryDispatcher(sink, queueCapacity = 4)
        try {
            assertTrue(dispatcher.submit(CarplayTelemetryLevel.INFO, "Carplay", "first"))
            assertTrue(sinkStarted.await(1, TimeUnit.SECONDS))

            val submitReturned = CountDownLatch(1)
            val queued = AtomicBoolean(false)
            Thread {
                queued.set(dispatcher.submit(CarplayTelemetryLevel.INFO, "Carplay", "second"))
                submitReturned.countDown()
            }.start()
            val returnedBeforeSinkRelease = submitReturned.await(1, TimeUnit.SECONDS)
            releaseSink.countDown()

            assertTrue("producer waited for synchronous file I/O", returnedBeforeSinkRelease)
            assertTrue(queued.get())
            assertTrue(dispatcher.awaitIdle())
        } finally {
            releaseSink.countDown()
            dispatcher.close()
        }
    }

    @Test
    fun importantTerminalResultUsesReservedCapacityUnderRoutinePressure() {
        val sinkStarted = CountDownLatch(1)
        val releaseSink = CountDownLatch(1)
        val captured = CopyOnWriteArrayList<CarplayTelemetryEvent>()
        val sink = CarplayTelemetrySink { event ->
            captured += event
            if (captured.size == 1) {
                sinkStarted.countDown()
                releaseSink.await(3, TimeUnit.SECONDS)
            }
            CarplayTelemetryWriteResult(mainWritten = true, verboseWritten = true)
        }
        val dispatcher = CarplayTelemetryDispatcher(sink, queueCapacity = 8)
        try {
            assertTrue(dispatcher.submit(CarplayTelemetryLevel.INFO, "Carplay", "ordinary_metric=first"))
            assertTrue(sinkStarted.await(1, TimeUnit.SECONDS))
            repeat(7) { index ->
                assertTrue(dispatcher.submit(CarplayTelemetryLevel.INFO, "Carplay", "ordinary_metric=$index"))
            }
            assertFalse(dispatcher.submit(CarplayTelemetryLevel.INFO, "Carplay", "ordinary_metric=overflow"))
            assertTrue(
                dispatcher.submit(
                    CarplayTelemetryLevel.INFO,
                    "Carplay",
                    "CARPLAY_ATTACH result=detached phase=detach",
                ),
            )
            releaseSink.countDown()
            assertTrue(dispatcher.awaitIdle())

            assertTrue(captured.any { it.message.contains("CARPLAY_ATTACH result=detached") })
            assertFalse(captured.any { it.message.contains("ordinary_metric=overflow") })
            assertTrue(
                captured.any {
                    it.message.contains("state=degraded") &&
                        it.message.contains("dropped_events=1") &&
                        it.message.contains("reason=priority_reserve")
                },
            )
        } finally {
            releaseSink.countDown()
            dispatcher.close()
        }
    }

    @Test
    fun failedDualTierWriteProducesOneCoalescedDegradedPipelineResult() {
        val callCount = AtomicInteger(0)
        val captured = CopyOnWriteArrayList<CarplayTelemetryEvent>()
        val sink = CarplayTelemetrySink { event ->
            captured += event
            if (callCount.incrementAndGet() == 1) {
                CarplayTelemetryWriteResult(
                    mainWritten = false,
                    verboseWritten = false,
                    reason = "dated_main=io:IOException;verbose=space:zero",
                )
            } else {
                CarplayTelemetryWriteResult(mainWritten = true, verboseWritten = true)
            }
        }
        CarplayTelemetryDispatcher(sink, queueCapacity = 4).use { dispatcher ->
            assertTrue(dispatcher.submit(CarplayTelemetryLevel.WARN, "Carplay", "CARPLAY_TIMEOUT phase=connect"))
            assertTrue(dispatcher.awaitIdle())

            assertEquals(2, captured.size)
            val degraded = captured.last().message
            assertTrue(degraded.contains("CARPLAY_TELEMETRY state=degraded result=partial"))
            assertTrue(degraded.contains("sink_failures=1"))
            assertTrue(degraded.contains("reason=file_sink_failure"))
            assertTrue(degraded.contains("last_sink_reason=dated_main=io:IOException;verbose=space:zero"))
        }
    }

    @Test
    fun appLogReceiptRequiresLegacyDatedMainAndVerboseWritesAndDistinguishesEarlyBuffering() {
        val success = CarplayTelemetryWriteResult.fromAppLog(
            datedMainWritten = true,
            datedMainReason = "",
            legacyMainWritten = true,
            verboseWritten = true,
            verboseReason = "",
            bufferedBeforeInit = false,
        )
        assertTrue(success.acceptedByAppLog)
        assertTrue(success.persistedBoth)

        val datedMainFailure = CarplayTelemetryWriteResult.fromAppLog(
            datedMainWritten = false,
            datedMainReason = "io:IOException",
            legacyMainWritten = true,
            verboseWritten = true,
            verboseReason = "",
            bufferedBeforeInit = false,
        )
        assertFalse(datedMainFailure.acceptedByAppLog)
        assertTrue(datedMainFailure.reason.contains("dated_main=io:IOException"))

        val legacyFailure = CarplayTelemetryWriteResult.fromAppLog(
            datedMainWritten = true,
            datedMainReason = "",
            legacyMainWritten = false,
            verboseWritten = true,
            verboseReason = "",
            bufferedBeforeInit = false,
        )
        assertFalse(legacyFailure.acceptedByAppLog)
        assertTrue(legacyFailure.reason.contains("legacy_main=write_failed"))

        val verboseFailure = CarplayTelemetryWriteResult.fromAppLog(
            datedMainWritten = true,
            datedMainReason = "",
            legacyMainWritten = true,
            verboseWritten = false,
            verboseReason = "io:IOException",
            bufferedBeforeInit = false,
        )
        assertFalse(verboseFailure.acceptedByAppLog)
        assertTrue(verboseFailure.reason.contains("verbose=io:IOException"))

        val buffered = CarplayTelemetryWriteResult.fromAppLog(
            datedMainWritten = false,
            datedMainReason = "buffered_before_init",
            legacyMainWritten = null,
            verboseWritten = false,
            verboseReason = "buffered_before_init",
            bufferedBeforeInit = true,
        )
        assertTrue(buffered.acceptedByAppLog)
        assertFalse(buffered.persistedBoth)
    }

    private class RecordingSink : CarplayTelemetrySink {
        val events = CopyOnWriteArrayList<CarplayTelemetryEvent>()

        override fun write(event: CarplayTelemetryEvent): CarplayTelemetryWriteResult {
            events += event
            return CarplayTelemetryWriteResult(mainWritten = true, verboseWritten = true)
        }
    }
}
