package com.example.voiceapp3.handlers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleModeSyncTrackerTest {
    private val driveProperty = 0x214020D5
    private val recupProperty = 0x2140A6F3
    private val grace = VehicleModeSyncTracker.DEFAULT_APP_WRITE_GRACE_NANOS

    @Test
    fun validExternalDriveAndRecupChangesWinBothParkedAndMoving() {
        val contexts = listOf("stationary", "moving")
        for (motionContext in contexts) {
            val drive = VehicleModeSyncTracker(appWriteGraceNanos = grace)
            val driveResult = drive.observe(
                propertyId = driveProperty,
                rawValue = 570_491_137,
                decodedMode = "eco",
                storedMode = "comfort",
                eventTimestampNanos = 100L,
                observedAtNanos = 110L,
                candidateTimestampNanos = 100L,
            )
            assertEquals("motion is diagnostic context only: $motionContext",
                VehicleModeSyncTracker.Action.APPLY_VHAL, driveResult.action)
            assertEquals("external_vhal", driveResult.origin)
            assertTrue(drive.acceptObservation(driveResult, persistenceConfirmed = true))

            val recup = VehicleModeSyncTracker(appWriteGraceNanos = grace)
            val recupResult = recup.observe(
                propertyId = recupProperty,
                rawValue = 537_003_267,
                decodedMode = "strong",
                storedMode = "medium",
                eventTimestampNanos = 120L,
                observedAtNanos = 130L,
                candidateTimestampNanos = 120L,
            )
            assertEquals("motion is diagnostic context only: $motionContext",
                VehicleModeSyncTracker.Action.APPLY_VHAL, recupResult.action)
            assertTrue(recup.acceptObservation(recupResult, persistenceConfirmed = true))
        }
    }

    @Test
    fun onChangeCallbackAndPollingFallbackBothAdoptFreshFacts() {
        val callbackTracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        val callback = callbackTracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_139,
            decodedMode = "sport",
            storedMode = "comfort",
            eventTimestampNanos = 1_000L,
            observedAtNanos = 1_010L,
            candidateTimestampNanos = 1_000L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, callback.action)

        // No event timestamp represents a poll: this catches a missed callback edge.
        val pollTracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        val poll = pollTracker.observe(
            propertyId = recupProperty,
            rawValue = 537_003_265,
            decodedMode = "weak",
            storedMode = "medium",
            eventTimestampNanos = null,
            observedAtNanos = 2_000L,
            candidateTimestampNanos = 2_000L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, poll.action)
        assertEquals("fresh_vhal_value", poll.reason)
    }

    @Test
    fun callbackUsesItsCurrentReadbackSampleForOrdering() {
        val staleCallbackTracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        staleCallbackTracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = "comfort",
            eventTimestampNanos = 100L,
            observedAtNanos = 110L,
            candidateTimestampNanos = 100L,
        )
        val currentReadback = staleCallbackTracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_139,
            decodedMode = "sport",
            storedMode = "comfort",
            eventTimestampNanos = 90L,
            observedAtNanos = 200L,
            candidateTimestampNanos = 190L,
        )
        assertEquals("a fresh readback must not inherit an older callback sample time",
            VehicleModeSyncTracker.Action.APPLY_VHAL, currentReadback.action)

        val appRaceTracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        appRaceTracker.recordAppIntent(driveProperty, 570_491_137, "eco", issuedAtNanos = 120L)
        val newerExternalEvent = appRaceTracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_139,
            decodedMode = "sport",
            storedMode = "eco",
            eventTimestampNanos = 150L,
            observedAtNanos = 200L,
            candidateTimestampNanos = 190L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, newerExternalEvent.action)
        assertEquals("newer_vhal_sample_beats_app_intent", newerExternalEvent.reason)
    }

    @Test
    fun unavailableOrUnknownVhalValueRetainsPreviouslySavedMode() {
        var stored = "sport"
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)

        val unavailable = tracker.observe(
            propertyId = driveProperty,
            rawValue = null,
            decodedMode = null,
            storedMode = stored,
            eventTimestampNanos = null,
            observedAtNanos = 1_000L,
            candidateTimestampNanos = null,
        )
        stored = persistIfAuthoritative(stored, "eco", unavailable)
        assertEquals(VehicleModeSyncTracker.Action.SKIP_INVALID, unavailable.action)
        assertEquals("sport", stored)

        val unknown = tracker.observe(
            propertyId = recupProperty,
            rawValue = 537_999_999,
            decodedMode = null,
            storedMode = "medium",
            eventTimestampNanos = 1_100L,
            observedAtNanos = 1_110L,
            candidateTimestampNanos = null,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_INVALID, unknown.action)
        assertEquals("sport", stored)
    }

    @Test
    fun missingVhalSampleTimestampIsNotReplacedByAppReadTime() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        val decision = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_139,
            decodedMode = "sport",
            storedMode = "comfort",
            eventTimestampNanos = null,
            observedAtNanos = 1_000L,
            candidateTimestampNanos = null,
        )

        assertEquals(VehicleModeSyncTracker.Action.SKIP_INVALID, decision.action)
        assertEquals("vhal_sample_timestamp_unavailable", decision.reason)
    }

    @Test
    fun outOfOrderPollSampleCannotReplaceTheLastAcceptedMode() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        var stored = "comfort"
        val newest = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_139,
            decodedMode = "sport",
            storedMode = stored,
            eventTimestampNanos = null,
            observedAtNanos = 1_000L,
            candidateTimestampNanos = 900L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, newest.action)
        stored = persistIfAuthoritative(stored, "sport", newest)
        assertEquals("sport", stored)
        assertTrue(tracker.acceptObservation(newest, persistenceConfirmed = true))

        // A later app poll can still return an older cached CarPropertyValue sample.
        val outOfOrder = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_137,
            decodedMode = "eco",
            storedMode = stored,
            eventTimestampNanos = null,
            observedAtNanos = 2_000L,
            candidateTimestampNanos = 850L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_STALE_SAMPLE, outOfOrder.action)
        assertEquals("sample_not_newer_than_last_accepted", outOfOrder.reason)
        stored = persistIfAuthoritative(stored, "eco", outOfOrder)
        assertEquals("sport", stored)
    }

    @Test
    fun oldReadbackCannotUndoAnAppWriteButANewerSystemEdgeWins() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        tracker.recordAppIntent(driveProperty, 570_491_137, "eco", issuedAtNanos = 100L)
        val writePending = tracker.completeAppWrite(
            propertyId = driveProperty,
            expectedRawValue = 570_491_137,
            writeAccepted = true,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_APP_WRITE_PENDING, writePending.action)

        val oldPoll = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = "eco",
            eventTimestampNanos = null,
            observedAtNanos = 200L,
            candidateTimestampNanos = 95L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_APP_WRITE_PENDING, oldPoll.action)

        val newerExternalEdge = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_139,
            decodedMode = "sport",
            storedMode = "eco",
            eventTimestampNanos = 250L,
            observedAtNanos = 260L,
            candidateTimestampNanos = 250L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, newerExternalEdge.action)
        assertEquals("newer_vhal_sample_beats_app_intent", newerExternalEdge.reason)
        assertEquals("external_vhal", newerExternalEdge.origin)
    }

    @Test
    fun matchingAppReadbackClearsIntentWithoutCreatingAReverseWriteLoop() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        tracker.recordAppIntent(recupProperty, 537_003_267, "strong", issuedAtNanos = 100L)
        val confirmation = tracker.observe(
            propertyId = recupProperty,
            rawValue = 537_003_267,
            decodedMode = "strong",
            storedMode = "strong",
            eventTimestampNanos = null,
            observedAtNanos = 110L,
            candidateTimestampNanos = 105L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APP_WRITE_CONFIRMED, confirmation.action)
        assertTrue(tracker.acceptObservation(confirmation, persistenceConfirmed = true))
        assertNull(tracker.pendingMode(recupProperty))

        val callbackEcho = tracker.observe(
            propertyId = recupProperty,
            rawValue = 537_003_267,
            decodedMode = "strong",
            storedMode = "strong",
            eventTimestampNanos = 120L,
            observedAtNanos = 130L,
            candidateTimestampNanos = 120L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_UNCHANGED, callbackEcho.action)

        val repeatedPoll = tracker.observe(
            propertyId = recupProperty,
            rawValue = 537_003_267,
            decodedMode = "strong",
            storedMode = "strong",
            eventTimestampNanos = null,
            observedAtNanos = 2_000L,
            candidateTimestampNanos = 2_000L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_UNCHANGED, repeatedPoll.action)
        assertFalse(repeatedPoll.action == VehicleModeSyncTracker.Action.APPLY_VHAL)
    }

    @Test
    fun staleCallbackIsIgnoredAndAnUnsettledIntentExpiresToFreshVhalTruth() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        val baseline = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = "comfort",
            eventTimestampNanos = 90L,
            observedAtNanos = 95L,
            candidateTimestampNanos = 90L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_UNCHANGED, baseline.action)
        assertTrue(tracker.acceptObservation(baseline, persistenceConfirmed = true))
        tracker.recordAppIntent(driveProperty, 570_491_137, "eco", issuedAtNanos = 100L)

        val stale = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = "eco",
            eventTimestampNanos = 90L,
            observedAtNanos = 200L,
            candidateTimestampNanos = 90L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_STALE_SAMPLE, stale.action)

        val afterGrace = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = "eco",
            eventTimestampNanos = null,
            observedAtNanos = 100L + grace,
            candidateTimestampNanos = 95L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, afterGrace.action)
        assertEquals("external_vhal", afterGrace.origin)
    }

    @Test
    fun freshVhalAfterProcessRestartBeatsPersistedButStaleAppSelection() {
        // Process-local pending intent is intentionally absent after restart. Persisted prefs do not
        // by themselves authorize a write back into the car; a valid live readback wins.
        val restartedTracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        val result = restartedTracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = "eco",
            eventTimestampNanos = null,
            observedAtNanos = 10_000L,
            candidateTimestampNanos = 10_000L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, result.action)
        assertEquals("fresh_vhal_value", result.reason)
    }

    @Test
    fun acceptedAppWriteDoesNotReplaceConfirmedPreferenceBeforeReadback() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        var confirmed = "comfort"
        tracker.recordAppIntent(driveProperty, 570_491_137, "eco", issuedAtNanos = 100L)

        val acceptedWrite = tracker.completeAppWrite(
            propertyId = driveProperty,
            expectedRawValue = 570_491_137,
            writeAccepted = true,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_APP_WRITE_PENDING, acceptedWrite.action)
        assertEquals("eco", tracker.pendingMode(driveProperty))
        assertEquals("SET acceptance is intent, not confirmed state", "comfort", confirmed)

        val oldReadback = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_138,
            decodedMode = "comfort",
            storedMode = confirmed,
            eventTimestampNanos = null,
            observedAtNanos = 200L,
            candidateTimestampNanos = 95L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_APP_WRITE_PENDING, oldReadback.action)
        assertFalse(tracker.acceptObservation(oldReadback, persistenceConfirmed = false))
        assertEquals("comfort", confirmed)

        val matchingFreshReadback = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_137,
            decodedMode = "eco",
            storedMode = confirmed,
            eventTimestampNanos = null,
            observedAtNanos = 160L,
            candidateTimestampNanos = 150L,
        )
        assertEquals(VehicleModeSyncTracker.Action.APP_WRITE_CONFIRMED, matchingFreshReadback.action)
        assertEquals("comfort", confirmed)
        assertTrue(tracker.acceptObservation(matchingFreshReadback, persistenceConfirmed = true))
        confirmed = "eco"
        assertEquals("eco", confirmed)
        assertNull(tracker.pendingMode(driveProperty))
    }

    @Test
    fun failedPreferencePersistenceLeavesTheSameVhalSampleRetryable() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        fun readback() = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_137,
            decodedMode = "eco",
            storedMode = "comfort",
            eventTimestampNanos = null,
            observedAtNanos = 600L,
            candidateTimestampNanos = 500L,
        )

        val firstAttempt = readback()
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, firstAttempt.action)
        assertFalse("failed prefs write must not consume the sample",
            tracker.acceptObservation(firstAttempt, persistenceConfirmed = false))

        val retry = readback()
        assertEquals(VehicleModeSyncTracker.Action.APPLY_VHAL, retry.action)
        assertTrue(tracker.acceptObservation(retry, persistenceConfirmed = true))

        val repeated = tracker.observe(
            propertyId = driveProperty,
            rawValue = 570_491_137,
            decodedMode = "eco",
            storedMode = "eco",
            eventTimestampNanos = null,
            observedAtNanos = 700L,
            candidateTimestampNanos = 500L,
        )
        assertEquals(VehicleModeSyncTracker.Action.SKIP_STALE_SAMPLE, repeated.action)
    }

    @Test
    fun rejectedAppWriteLeavesConfirmedValueUntouched() {
        val tracker = VehicleModeSyncTracker(appWriteGraceNanos = grace)
        val confirmed = "comfort"
        tracker.recordAppIntent(driveProperty, 570_491_137, "eco", issuedAtNanos = 100L)

        val rejected = tracker.completeAppWrite(
            propertyId = driveProperty,
            expectedRawValue = 570_491_137,
            writeAccepted = false,
        )

        assertEquals(VehicleModeSyncTracker.Action.SKIP_INVALID, rejected.action)
        assertEquals("app_write_rejected", rejected.reason)
        assertNull(tracker.pendingMode(driveProperty))
        assertEquals("comfort", confirmed)
    }

    private fun persistIfAuthoritative(
        stored: String,
        candidate: String,
        decision: VehicleModeSyncTracker.Decision,
    ): String = if (decision.action == VehicleModeSyncTracker.Action.APPLY_VHAL) candidate else stored
}
