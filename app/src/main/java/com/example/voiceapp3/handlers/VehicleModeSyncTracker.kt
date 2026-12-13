package com.example.voiceapp3.handlers

/**
 * Small, Android-free policy for resolving app writes against fresh VHAL observations.
 *
 * A recent app selection is protected only while its accepted VHAL write is settling. A matching
 * readback confirms and clears that intent. A current VHAL sample timestamped after the app intent
 * is newer evidence and wins immediately; otherwise a bounded grace period prevents a pre-intent
 * readback from undoing the just-issued app command. After the grace period, the current snapshot
 * wins even when an ON_CHANGE property's last-update timestamp is old.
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
        SKIP_STALE_SAMPLE,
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
    /** Highest valid VHAL sample accepted for each property; app read times are never substituted. */
    private val lastAcceptedSampleTimestampNanos = mutableMapOf<Int, Long>()

    fun recordAppIntent(propertyId: Int, rawValue: Int, mode: String, issuedAtNanos: Long) {
        appIntents[propertyId] = AppIntent(rawValue, mode, issuedAtNanos)
    }

    /**
     * Finish the VHAL SET call. This method deliberately receives no raw readback: only
     * [observe] can confirm an intent, and it requires the typed readback's actual sample time.
     */
    fun completeAppWrite(
        propertyId: Int,
        expectedRawValue: Int,
        writeAccepted: Boolean,
    ): Decision {
        val intent = appIntents[propertyId]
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
     * Decide whether one VHAL observation is authoritative. [eventTimestampNanos] is the callback
     * edge time retained for validation/diagnostics. [candidateTimestampNanos] is the timestamp
     * attached to the current typed CarPropertyValue readback and orders both callback and polling
     * snapshots. A successful current snapshot has no hard age cutoff; only non-increasing sample
     * order is stale.
     */
    fun observe(
        propertyId: Int,
        rawValue: Int?,
        decodedMode: String?,
        storedMode: String?,
        eventTimestampNanos: Long?,
        observedAtNanos: Long,
        candidateTimestampNanos: Long?,
    ): Decision {
        if (rawValue == null || decodedMode == null) {
            return Decision(
                Action.SKIP_INVALID,
                if (rawValue == null) "vhal_read_unavailable" else "unrecognized_vhal_raw",
                "vhal",
            )
        }
        if (eventTimestampNanos != null &&
            (eventTimestampNanos <= 0L || eventTimestampNanos > observedAtNanos)) {
            return Decision(Action.SKIP_INVALID, "invalid_callback_timestamp", "vhal")
        }

        val sampleTimestampNanos = candidateTimestampNanos
            ?: return Decision(Action.SKIP_INVALID, "vhal_sample_timestamp_unavailable", "vhal")
        if (sampleTimestampNanos <= 0L || sampleTimestampNanos > observedAtNanos) {
            return Decision(Action.SKIP_INVALID, "invalid_candidate_timestamp", "vhal")
        }
        val last = lastAcceptedSampleTimestampNanos[propertyId]
        if (last != null && sampleTimestampNanos <= last) {
            return Decision(Action.SKIP_STALE_SAMPLE, "sample_not_newer_than_last_accepted", "vhal")
        }

        val appIntent = appIntents[propertyId]
        if (appIntent != null) {
            if (rawValue == appIntent.rawValue && decodedMode == appIntent.mode) {
                appIntents.remove(propertyId)
                remember(propertyId, sampleTimestampNanos)
                return Decision(Action.APP_WRITE_CONFIRMED, "callback_or_poll_matches_app_intent", "app")
            }

            // The current CarPropertyValue sample itself must be newer than the app command before
            // a differing VHAL value can defeat the pending intent; callback age alone is not proof.
            if (sampleTimestampNanos > appIntent.issuedAtNanos) {
                appIntents.remove(propertyId)
                remember(propertyId, sampleTimestampNanos)
                return Decision(Action.APPLY_VHAL, "newer_vhal_sample_beats_app_intent", "external_vhal")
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
        lastAcceptedSampleTimestampNanos[propertyId] = maxOf(
            lastAcceptedSampleTimestampNanos[propertyId] ?: Long.MIN_VALUE,
            timestampNanos,
        )
    }

    companion object {
        const val DEFAULT_APP_WRITE_GRACE_NANOS = 3_000_000_000L
    }
}
