package com.example.voiceapp3.handlers

/**
 * Small, Android-free policy for resolving app writes against fresh VHAL observations.
 *
 * A recent app selection is protected only while its accepted VHAL write is settling. A matching
 * readback confirms and clears that intent. A VHAL change event timestamped after the app intent is
 * newer evidence and wins immediately; otherwise a bounded grace period prevents a stale readback
 * from undoing the just-issued app command. After the grace period, the current VHAL fact wins.
 *
 * Poll observations have no VHAL event timestamp, so [observe] receives their monotonic read time
 * separately. This policy deliberately has no vehicle-motion input: stationary/moving is context,
 * never a gate on synchronization.
 */
internal class VehicleModeSyncTracker(
    private val appWriteGraceNanos: Long = DEFAULT_APP_WRITE_GRACE_NANOS,
) {
    enum class Action {
        APPLY_VHAL,
        APP_WRITE_CONFIRMED,
        SKIP_UNCHANGED,
        SKIP_APP_WRITE_PENDING,
        SKIP_INVALID,
        SKIP_STALE_CALLBACK,
    }

    data class Decision(
        val action: Action,
        val reason: String,
        val origin: String,
    )

    private data class AppIntent(
        val rawValue: Int,
        val mode: String,
        val issuedAtNanos: Long,
    )

    private val appIntents = mutableMapOf<Int, AppIntent>()
    private val lastConfirmedVhalTimestampNanos = mutableMapOf<Int, Long>()

    fun recordAppIntent(propertyId: Int, rawValue: Int, mode: String, issuedAtNanos: Long) {
        appIntents[propertyId] = AppIntent(rawValue, mode, issuedAtNanos)
    }

    /**
     * Finish the write path using the immediate nullable VHAL readback. An unavailable readback
     * keeps an accepted intent pending for the bounded grace window; a rejected write does not.
     */
    fun completeAppWrite(
        propertyId: Int,
        expectedRawValue: Int,
        writeAccepted: Boolean,
        readbackRawValue: Int?,
        observedAtNanos: Long,
    ): Decision {
        val intent = appIntents[propertyId]
        if (readbackRawValue == expectedRawValue) {
            appIntents.remove(propertyId)
            lastConfirmedVhalTimestampNanos[propertyId] = maxOf(
                lastConfirmedVhalTimestampNanos[propertyId] ?: Long.MIN_VALUE,
                observedAtNanos,
            )
            return Decision(Action.APP_WRITE_CONFIRMED, "immediate_readback_matches", "app")
        }
        if (!writeAccepted) {
            appIntents.remove(propertyId)
            return Decision(Action.SKIP_INVALID, "app_write_rejected", "app")
        }
        if (intent == null || intent.rawValue != expectedRawValue) {
            return Decision(Action.SKIP_INVALID, "app_intent_missing", "app")
        }
        return Decision(Action.SKIP_APP_WRITE_PENDING, "awaiting_vhal_confirmation", "app")
    }

    /**
     * Decide whether one VHAL observation is authoritative. [eventTimestampNanos] is present only
     * for a value delivered by an ON_CHANGE callback; a poll uses null and [observedAtNanos]. When a
     * callback is followed by a different current readback, [candidateTimestampNanos] timestamps
     * that readback independently while the callback timestamp remains ordering evidence.
     */
    fun observe(
        propertyId: Int,
        rawValue: Int?,
        decodedMode: String?,
        storedMode: String?,
        eventTimestampNanos: Long?,
        observedAtNanos: Long,
        candidateTimestampNanos: Long? = null,
    ): Decision {
        if (rawValue == null || decodedMode == null) {
            return Decision(
                Action.SKIP_INVALID,
                if (rawValue == null) "vhal_read_unavailable" else "unrecognized_vhal_raw",
                "vhal",
            )
        }
        if (eventTimestampNanos != null && eventTimestampNanos <= 0L) {
            return Decision(Action.SKIP_INVALID, "invalid_callback_timestamp", "vhal")
        }

        val sampleTimestampNanos = candidateTimestampNanos ?: eventTimestampNanos ?: observedAtNanos
        if (sampleTimestampNanos <= 0L) {
            return Decision(Action.SKIP_INVALID, "invalid_candidate_timestamp", "vhal")
        }
        if (eventTimestampNanos != null) {
            val last = lastConfirmedVhalTimestampNanos[propertyId]
            if (last != null && sampleTimestampNanos <= last) {
                return Decision(Action.SKIP_STALE_CALLBACK, "callback_older_than_last_readback", "vhal")
            }
        }

        val appIntent = appIntents[propertyId]
        if (appIntent != null) {
            if (rawValue == appIntent.rawValue && decodedMode == appIntent.mode) {
                appIntents.remove(propertyId)
                remember(propertyId, sampleTimestampNanos)
                return Decision(Action.APP_WRITE_CONFIRMED, "callback_or_poll_matches_app_intent", "app")
            }

            // A post-intent ON_CHANGE edge proves that the value is newer than the app command.
            // It is then safe to adopt the actual car value immediately, even inside the grace.
            if (eventTimestampNanos != null && eventTimestampNanos > appIntent.issuedAtNanos) {
                appIntents.remove(propertyId)
                remember(propertyId, sampleTimestampNanos)
                return Decision(Action.APPLY_VHAL, "newer_vhal_event_beats_app_intent", "external_vhal")
            }

            val ageNanos = (observedAtNanos - appIntent.issuedAtNanos).coerceAtLeast(0L)
            if (ageNanos < appWriteGraceNanos) {
                return Decision(Action.SKIP_APP_WRITE_PENDING, "awaiting_app_write_readback", "app")
            }
            // The write did not settle within the bounded window. Do not keep retrying stale intent;
            // the fresh VHAL observation is now authoritative.
            appIntents.remove(propertyId)
        }

        remember(propertyId, sampleTimestampNanos)
        return if (storedMode == decodedMode) {
            Decision(Action.SKIP_UNCHANGED, "prefs_already_match_vhal", "external_vhal")
        } else {
            Decision(Action.APPLY_VHAL, "fresh_vhal_value", "external_vhal")
        }
    }

    private fun remember(propertyId: Int, timestampNanos: Long) {
        lastConfirmedVhalTimestampNanos[propertyId] = maxOf(
            lastConfirmedVhalTimestampNanos[propertyId] ?: Long.MIN_VALUE,
            timestampNanos,
        )
    }

    companion object {
        const val DEFAULT_APP_WRITE_GRACE_NANOS = 3_000_000_000L
    }
}
