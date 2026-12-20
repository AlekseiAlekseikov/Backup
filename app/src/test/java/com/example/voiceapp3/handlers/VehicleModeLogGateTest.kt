package com.example.voiceapp3.handlers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleModeLogGateTest {
    @Test
    fun firstObservationAndStateTransitionsAreLoggedImmediately() {
        val gate = VehicleModeLogGate(repeatSummaryIntervalNanos = 100L)

        val initial = gate.observe(propertyId = 1, fingerprint = "available|comfort", nowNanos = 10L)
        assertTrue(initial.shouldLog)
        assertEquals(VehicleModeLogGate.Kind.INITIAL, initial.kind)

        val change = gate.observe(propertyId = 1, fingerprint = "available|sport", nowNanos = 20L)
        assertTrue(change.shouldLog)
        assertEquals(VehicleModeLogGate.Kind.CHANGE, change.kind)
        assertEquals(0L, change.suppressedCount)
    }

    @Test
    fun repeatedPollingIsCoalescedIntoBoundedPeriodicSummary() {
        val gate = VehicleModeLogGate(repeatSummaryIntervalNanos = 100L)
        gate.observe(propertyId = 1, fingerprint = "available|comfort", nowNanos = 0L)

        assertFalse(gate.observe(1, "available|comfort", 10L).shouldLog)
        assertFalse(gate.observe(1, "available|comfort", 20L).shouldLog)
        val summary = gate.observe(1, "available|comfort", 100L)
        assertTrue(summary.shouldLog)
        assertEquals(VehicleModeLogGate.Kind.REPEAT_SUMMARY, summary.kind)
        assertEquals(3L, summary.suppressedCount)

        val nextRepeat = gate.observe(1, "available|comfort", 101L)
        assertFalse(nextRepeat.shouldLog)
        assertEquals(1L, nextRepeat.suppressedCount)
    }

    @Test
    fun forcedTerminalFactCarriesSuppressedCountAndResetsWindow() {
        val gate = VehicleModeLogGate(repeatSummaryIntervalNanos = 100L)
        gate.observe(propertyId = 2, fingerprint = "pending", nowNanos = 0L)
        gate.observe(propertyId = 2, fingerprint = "pending", nowNanos = 10L)

        val terminal = gate.observe(
            propertyId = 2,
            fingerprint = "confirmed",
            nowNanos = 20L,
            force = true,
        )
        assertTrue(terminal.shouldLog)
        assertEquals(VehicleModeLogGate.Kind.CHANGE, terminal.kind)
        assertEquals(1L, terminal.suppressedCount)

        val forcedRepeat = gate.observe(
            propertyId = 2,
            fingerprint = "confirmed",
            nowNanos = 30L,
            force = true,
        )
        assertTrue(forcedRepeat.shouldLog)
        assertEquals(VehicleModeLogGate.Kind.FORCED, forcedRepeat.kind)
        assertEquals(0L, forcedRepeat.suppressedCount)
    }

    @Test
    fun retainedStateIsBoundedByPropertyCount() {
        val gate = VehicleModeLogGate(
            repeatSummaryIntervalNanos = 100L,
            maxTrackedProperties = 2,
        )
        gate.observe(1, "a", 1L)
        gate.observe(2, "b", 2L)
        gate.observe(3, "c", 3L)
        assertEquals(2, gate.trackedPropertyCount())

        // Oldest entry is evicted; seeing it again is a fresh baseline, not unbounded key growth.
        val firstAgain = gate.observe(1, "a", 4L)
        assertEquals(VehicleModeLogGate.Kind.INITIAL, firstAgain.kind)
        assertEquals(2, gate.trackedPropertyCount())
    }
}
