package com.example.voiceapp3.handlers

/**
 * Small, Android-free policy for resolving app writes against fresh VHAL observations.
 *
 * App intent is process-local and is never treated as confirmed mode. A mode sample is committed
 * to the ordering watermark only after its preference write succeeds (or the confirmed preference
 * already matches). This lets a failed prefs write retry the same still-current VHAL sample.
 *
 * A recent app selection is protected only while its accepted VHAL write is settling. A matching
 * sample newer than the intent confirms it. A newer differing sample is authoritative immediately.
 * A valid current snapshot with an older ON_CHANGE timestamp is considered only after the bounded
 * grace expires; an invalid or out-of-order sample never overwrites the last confirmed value.
 *
 * Poll observations have no VHAL event timestamp, so [observe] receives their monotonic read time
 * separately. Vehicle motion is deliberately absent: it is diagnostic context, never a sync gate.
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
        /** Present on readback decisions so built-in logs can correlate the decision to its input. */
        val propertyId: Int? = null,
        val candidateTimestampNanos: Long? = null,
        val intentTimestampNanos: Long? = null,
        /** Clear this exact intent only after the observation is accepted, or when it expired stale. */
        val clearIntentOnAccept: Boolean = false,
    )

    private data class AppIntent(
        val rawValue: Int,
        val mode: String,
        val issuedAtNanos: Long,
    )

    private val appIntents = mutableMapOf<Int, AppIntent>()
    /** Highest successfully resolved VHAL sample per property; app read time is never substituted. */
    private val lastAcceptedSampleTimestampNanos = mutableMapOf<Int, Long>()

    fun recordAppIntent(propertyId: Int, rawValue: Int, mode: String, issuedAtNanos: Long) {
        appIntents[propertyId] = AppIntent(rawValue, mode, issuedAtNanos)
    }

    fun pendingMode(propertyId: Int): String? = appIntents[propertyId]?.mode

    fun pendingIntentTimestampNanos(propertyId: Int): Long? = appIntents[propertyId]?.issuedAtNanos

    /**
     * Finish the VHAL SET call. It deliberately receives no raw readback: only [observe] can
     * confirm an intent, and it requires a trustworthy typed sample newer than that intent.
     */
    fun completeAppWrite(
        propertyId: Int,
        expectedRawValue: Int,
        writeAccepted: Boolean,
    ): Decision {
        val intent = appIntents[propertyId]
        if (!writeAccepted) {
            appIntents.remove(propertyId)
            return Decision(
                Action.SKIP_INVALID,
                "app_write_rejected",
                "app",
                propertyId = propertyId,
                intentTimestampNanos = intent?.issuedAtNanos,
            )
        }
        if (intent == null || intent.rawValue != expectedRawValue) {
            return Decision(
                Action.SKIP_INVALID,
                "app_intent_missing",
                "app",
                propertyId = propertyId,
                intentTimestampNanos = intent?.issuedAtNanos,
            )
        }
        return Decision(
            Action.SKIP_APP_WRITE_PENDING,
            "awaiting_vhal_confirmation",
            "app",
            propertyId = propertyId,
            intentTimestampNanos = intent.issuedAtNanos,
        )
    }

    /**
     * Decide whether one VHAL observation is authoritative. [eventTimestampNanos] is the callback
     * edge time retained for validation/diagnostics. [candidateTimestampNanos] is the timestamp
     * attached to the current typed CarPropertyValue readback and orders callback and poll facts.
     * This method is intentionally non-committing; the caller must call [acceptObservation] after
     * it has either persisted the confirmed mode or verified that the saved mode already matches.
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
        val appIntent = appIntents[propertyId]
        if (rawValue == null || decodedMode == null) {
            return decision(Action.SKIP_INVALID,
                if (rawValue == null) "vhal_read_unavailable" else "unrecognized_vhal_raw",
                propertyId, candidateTimestampNanos, appIntent?.issuedAtNanos)
        }
        if (eventTimestampNanos != null &&
            (eventTimestampNanos <= 0L || eventTimestampNanos > observedAtNanos)) {
            return decision(Action.SKIP_INVALID, "invalid_callback_timestamp",
                propertyId, candidateTimestampNanos, appIntent?.issuedAtNanos)
        }

        val sampleTimestampNanos = candidateTimestampNanos
            ?: return decision(Action.SKIP_INVALID, "vhal_sample_timestamp_unavailable",
                propertyId, null, appIntent?.issuedAtNanos)
        if (sampleTimestampNanos <= 0L || sampleTimestampNanos > observedAtNanos) {
            return decision(Action.SKIP_INVALID, "invalid_candidate_timestamp",
                propertyId, sampleTimestampNanos, appIntent?.issuedAtNanos)
        }

        val last = lastAcceptedSampleTimestampNanos[propertyId]
        if (last != null && sampleTimestampNanos <= last) {
            val intentExpired = appIntent != null &&
                elapsedSince(observedAtNanos, appIntent.issuedAtNanos) >= appWriteGraceNanos
            return decision(
                Action.SKIP_STALE_SAMPLE,
                if (intentExpired) "app_intent_expired_stale_sample" else "sample_not_newer_than_last_accepted",
                propertyId,
                sampleTimestampNanos,
                appIntent?.issuedAtNanos,
                clearIntentOnAccept = intentExpired,
            )
        }

        if (appIntent != null) {
            val sampleIsNewerThanIntent = sampleTimestampNanos > appIntent.issuedAtNanos
            if (sampleIsNewerThanIntent) {
                if (rawValue == appIntent.rawValue && decodedMode == appIntent.mode) {
                    return decision(
                        Action.APP_WRITE_CONFIRMED,
                        "vhal_sample_after_app_intent_matches",
                        propertyId,
                        sampleTimestampNanos,
                        appIntent.issuedAtNanos,
                        clearIntentOnAccept = true,
                    )
                }
                return if (storedMode == decodedMode) {
                    decision(
                        Action.SKIP_UNCHANGED,
                        "newer_vhal_sample_matches_confirmed_prefs",
                        propertyId,
                        sampleTimestampNanos,
                        appIntent.issuedAtNanos,
                        clearIntentOnAccept = true,
                    )
                } else {
                    decision(
                        Action.APPLY_VHAL,
                        "newer_vhal_sample_beats_app_intent",
                        propertyId,
                        sampleTimestampNanos,
                        appIntent.issuedAtNanos,
                        clearIntentOnAccept = true,
                    )
                }
            }

            // Re-selecting an already confirmed mode needs no new confirmation or prefs write.
            if (rawValue == appIntent.rawValue && decodedMode == appIntent.mode &&
                storedMode == decodedMode) {
                return decision(
                    Action.SKIP_UNCHANGED,
                    "requested_mode_already_confirmed",
                    propertyId,
                    sampleTimestampNanos,
                    appIntent.issuedAtNanos,
                    clearIntentOnAccept = true,
                )
            }

            if (elapsedSince(observedAtNanos, appIntent.issuedAtNanos) < appWriteGraceNanos) {
                return decision(
                    Action.SKIP_APP_WRITE_PENDING,
                    "awaiting_app_write_readback",
                    propertyId,
                    sampleTimestampNanos,
                    appIntent.issuedAtNanos,
                )
            }

            // The intent is no longer protected. The current typed readback wins, but remains a
            // VHAL fact (not an app confirmation) because its sample timestamp predates the intent.
            return if (storedMode == decodedMode) {
                decision(
                    Action.SKIP_UNCHANGED,
                    "app_intent_expired_vhal_matches_confirmed_prefs",
                    propertyId,
                    sampleTimestampNanos,
                    appIntent.issuedAtNanos,
                    clearIntentOnAccept = true,
                )
            } else {
                decision(
                    Action.APPLY_VHAL,
                    "app_intent_expired_current_vhal_snapshot",
                    propertyId,
                    sampleTimestampNanos,
                    appIntent.issuedAtNanos,
                    clearIntentOnAccept = true,
                )
            }
        }

        return if (storedMode == decodedMode) {
            decision(Action.SKIP_UNCHANGED, "prefs_already_match_vhal",
                propertyId, sampleTimestampNanos, null)
        } else {
            decision(Action.APPLY_VHAL, "fresh_vhal_value",
                propertyId, sampleTimestampNanos, null)
        }
    }

    /**
     * Commit ordering state only after a preference save succeeded or the confirmed value was
     * already present. Expired out-of-order samples may discard only their matching app intent;
     * they never advance the VHAL watermark or alter saved preferences.
     */
    fun acceptObservation(decision: Decision, persistenceConfirmed: Boolean): Boolean {
        val propertyId = decision.propertyId ?: return false
        if (decision.action == Action.SKIP_STALE_SAMPLE) {
            if (decision.clearIntentOnAccept) clearIntentIfMatches(propertyId, decision.intentTimestampNanos)
            return false
        }
        if (!persistenceConfirmed) return false
        if (decision.action !in setOf(Action.APPLY_VHAL, Action.APP_WRITE_CONFIRMED, Action.SKIP_UNCHANGED)) {
            return false
        }
        val sampleTimestamp = decision.candidateTimestampNanos ?: return false
        val last = lastAcceptedSampleTimestampNanos[propertyId]
        if (last != null && sampleTimestamp <= last) return false
        lastAcceptedSampleTimestampNanos[propertyId] = sampleTimestamp
        if (decision.clearIntentOnAccept) clearIntentIfMatches(propertyId, decision.intentTimestampNanos)
        return true
    }

    private fun clearIntentIfMatches(propertyId: Int, intentTimestampNanos: Long?) {
        val current = appIntents[propertyId] ?: return
        if (intentTimestampNanos == null || current.issuedAtNanos == intentTimestampNanos) {
            appIntents.remove(propertyId)
        }
    }

    private fun decision(
        action: Action,
        reason: String,
        propertyId: Int,
        candidateTimestampNanos: Long?,
        intentTimestampNanos: Long?,
        clearIntentOnAccept: Boolean = false,
    ) = Decision(
        action = action,
        reason = reason,
        origin = if (action == Action.APP_WRITE_CONFIRMED || action == Action.SKIP_APP_WRITE_PENDING) "app" else "external_vhal",
        propertyId = propertyId,
        candidateTimestampNanos = candidateTimestampNanos,
        intentTimestampNanos = intentTimestampNanos,
        clearIntentOnAccept = clearIntentOnAccept,
    )

    private fun elapsedSince(nowNanos: Long, thenNanos: Long): Long =
        (nowNanos - thenNanos).coerceAtLeast(0L)

    companion object {
        const val DEFAULT_APP_WRITE_GRACE_NANOS = 3_000_000_000L
    }
}
