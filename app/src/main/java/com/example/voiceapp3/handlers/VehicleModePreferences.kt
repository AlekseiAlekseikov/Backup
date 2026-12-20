package com.example.voiceapp3.handlers

import android.content.Context
import android.os.SystemClock
import com.example.voiceapp3.car.Ex2Vehicle
import com.example.voiceapp3.car.VehicleIntReadback
import com.example.voiceapp3.car.VehiclePropertyHelper
import com.example.voiceapp3.tools.AppLog
import com.example.voiceapp3.tools.Prefs2
import com.example.voiceapp3.tools.Toggles45

/** Durable app selections and reverse synchronization of the two live EX2 VHAL modes. */
internal object VehicleModePreferences {
    const val DRIVE_KEY = "vehicle_mode"
    const val RECUP_KEY = "recuperation_mode"
    private const val LEGACY_DRIVE_KEY = "vehicle_drive_mode_selected"
    private const val LEGACY_RECUP_KEY = "vehicle_recup_mode_selected"

    private data class MotionContext(
        val speed: Float?,
        val gear: Int?,
        val state: VehicleModeModel.MotionState,
        val observedAtNanos: Long?,
    )

    private data class LiveModes(
        val drive: VehicleModeReadback,
        val recup: VehicleModeReadback,
        val motion: MotionContext,
    )

    /** Serializes app commands, callbacks, and polling observations into one decision stream. */
    private val applyLock = Any()
    private val syncTracker = VehicleModeSyncTracker()
    private val modeLogGate = VehicleModeLogGate()
    private var lastMotionContext = MotionContext(null, null, VehicleModeModel.MotionState.UNKNOWN, null)

    fun savedDrive(context: Context): String? = readDriveMode(context, migrateLegacy = false)

    fun savedRecup(context: Context): String? = readRecupMode(context, migrateLegacy = false)

    /**
     * An explicit app choice is a process-local intent, not a confirmed preference. The saved
     * value changes only after a matching trustworthy VHAL sample or a newer external fact.
     */
    fun selectDrive(context: Context, helper: VehiclePropertyHelper, raw: String): Boolean =
        selectMode(
            context = context,
            helper = helper,
            raw = raw,
            propertyId = Ex2Vehicle.DRIVE_MODE,
            normalize = VehicleModeModel::normalizeDrive,
            toValue = VehicleModeModel::driveValue,
        )

    fun selectRecup(context: Context, helper: VehiclePropertyHelper, raw: String): Boolean =
        selectMode(
            context = context,
            helper = helper,
            raw = raw,
            propertyId = Ex2Vehicle.RECUP_MODE,
            normalize = VehicleModeModel::normalizeRecup,
            toValue = VehicleModeModel::recupValue,
        )

    private fun selectMode(
        context: Context,
        helper: VehiclePropertyHelper,
        raw: String,
        propertyId: Int,
        normalize: (String?) -> String?,
        toValue: (String?) -> Int?,
    ): Boolean {
        val mode = normalize(raw) ?: return false
        synchronized(applyLock) {
            val value = toValue(mode) ?: return false
            val confirmedBefore = storedModeForProperty(context, propertyId, migrateLegacy = false)
            val intentAt = SystemClock.elapsedRealtimeNanos()
            val operationId = modeOperationId(propertyId, intentAt)
            syncTracker.recordAppIntent(propertyId, value, mode, intentAt)
            AppLog.i(TAG, "mode_intent op_id=$operationId source=app " +
                "property_id=${propertyHex(propertyId)} requested=$mode raw=$value " +
                "intent_ts_ns=$intentAt confirmed_before=${confirmedBefore ?: "unknown"} " +
                "result=queued reason=explicit_selection")
            val writeStartedAt = SystemClock.elapsedRealtimeNanos()
            val writeOutcome = runCatching { Ex2Vehicle.setInt(helper, propertyId, 0, value) }
            val written = writeOutcome.getOrDefault(false)
            val writeError = writeOutcome.exceptionOrNull()?.javaClass?.simpleName
            val observedAt = SystemClock.elapsedRealtimeNanos()
            val confirmation = syncTracker.completeAppWrite(
                propertyId = propertyId,
                expectedRawValue = value,
                writeAccepted = written,
            )
            logAppWrite(
                propertyId = propertyId,
                rawValue = value,
                mode = mode,
                intentAtNanos = intentAt,
                writeStartedAtNanos = writeStartedAt,
                writeAccepted = written,
                writeError = writeError,
                confirmedBeforeMode = confirmedBefore,
                confirmation = confirmation,
                observedAtNanos = observedAt,
                motion = lastMotionContext,
            )
            return written
        }
    }

    /** Confirm the command handler's typed VHAL readback without issuing another VHAL call. */
    fun syncAppModeReadback(
        context: Context,
        propertyId: Int,
        rawReadback: VehicleIntReadback,
        trigger: String,
    ): Boolean = synchronized(applyLock) {
        val readback = VehicleModeReadback.from(rawReadback, expectedAreaId = 0)
        val observedAt = rawReadback.readTimestampNanos ?: SystemClock.elapsedRealtimeNanos()
        syncModeObservation(
            context = context,
            propertyId = propertyId,
            readback = readback,
            storedMode = storedModeForProperty(context, propertyId, migrateLegacy = false),
            source = "app_readback",
            trigger = trigger,
            eventTimestampNanos = null,
            observedAtNanos = observedAt,
            motion = lastMotionContext,
        )
    }

    /**
     * Polling reconciliation used at service start, wake, and as a callback-loss fallback. Every
     * valid mode readback is authoritative regardless of motion; speed/gear are logged as context
     * only. Missing, failed, or unknown raw values leave the corresponding saved preference intact.
     */
    fun syncLiveModesFromVhal(
        context: Context,
        helper: VehiclePropertyHelper,
        trigger: String,
    ): Boolean = synchronized(applyLock) {
        val live = readLiveModes(helper)
        val observedAt = SystemClock.elapsedRealtimeNanos()
        val driveUpdated = syncModeObservation(
            context = context,
            propertyId = Ex2Vehicle.DRIVE_MODE,
            readback = live.drive,
            storedMode = readDriveMode(context, migrateLegacy = false),
            source = "vhal_poll",
            trigger = trigger,
            eventTimestampNanos = null,
            observedAtNanos = live.drive.readTimestampNanos ?: observedAt,
            motion = live.motion,
        )
        val recupUpdated = syncModeObservation(
            context = context,
            propertyId = Ex2Vehicle.RECUP_MODE,
            readback = live.recup,
            storedMode = readRecupMode(context, migrateLegacy = false),
            source = "vhal_poll",
            trigger = trigger,
            eventTimestampNanos = null,
            observedAtNanos = live.recup.readTimestampNanos ?: observedAt,
            motion = live.motion,
        )
        val updated = listOfNotNull(
            "drive".takeIf { driveUpdated },
            "recup".takeIf { recupUpdated },
        ).ifEmpty { listOf("none") }.joinToString(",")
        if (driveUpdated || recupUpdated) {
            AppLog.i(TAG, "vhal_sync source=vhal_poll trigger=$trigger prefs_updated=$updated " +
                "motion=${live.motion.state.name.lowercase()} result=updated")
        }
        driveUpdated || recupUpdated
    }

    /**
     * Re-read an ON_CHANGE callback value before persisting it. If the callback was overtaken by a
     * later VHAL value, use that current readback as the candidate; the 2-second poll remains the
     * fallback if the property cannot be read here.
     */
    fun syncModeEventFromVhal(
        context: Context,
        helper: VehiclePropertyHelper,
        event: VehicleModeVhalEvent,
        trigger: String = "on_change",
    ): Boolean = synchronized(applyLock) {
        if (event.propertyId != Ex2Vehicle.DRIVE_MODE && event.propertyId != Ex2Vehicle.RECUP_MODE) {
            logModeSkip(
                propertyId = event.propertyId,
                source = "vhal_callback",
                trigger = trigger,
                rawValue = event.rawValue,
                decodedMode = null,
                eventTimestampNanos = event.timestampNanos,
                observedAtNanos = SystemClock.elapsedRealtimeNanos(),
                motion = readMotionContext(helper),
                reason = "unsupported_mode_property",
                status = null,
            )
            return@synchronized false
        }

        // A callback only wakes reconciliation. The policy always evaluates the current typed VHAL
        // readback, not the callback payload's possibly delayed raw value.
        val readback = VehicleModeReadback.from(
            helper.getVehicleIntPropertyReadback(event.propertyId, 0),
            expectedAreaId = 0,
        )
        val readAt = readback.readTimestampNanos ?: SystemClock.elapsedRealtimeNanos()
        val isSameRaw = readback.rawValue == event.rawValue
        val source = if (isSameRaw) "vhal_callback" else "vhal_callback_readback"
        val stored = storedModeForProperty(context, event.propertyId, migrateLegacy = false)
        syncModeObservation(
            context = context,
            propertyId = event.propertyId,
            readback = readback,
            storedMode = stored,
            source = source,
            trigger = trigger,
            // Keep callback edge time for diagnostics/validation; only the actual CarPropertyValue
            // sample timestamp is compared to the last accepted sample.
            eventTimestampNanos = event.timestampNanos,
            observedAtNanos = readAt,
            motion = readMotionContext(helper),
            callbackRawValue = event.rawValue.takeIf { !isSameRaw },
        )
    }

    /** Log unavailable/error callback facts without changing either preference. */
    fun noteUnavailableVhalEvent(
        helper: VehiclePropertyHelper,
        event: VehicleModeVhalUnavailable,
        trigger: String = "on_change",
    ) = synchronized(applyLock) {
        val observedAt = SystemClock.elapsedRealtimeNanos()
        val timestamp = event.timestampNanos
        val ageMs = timestamp?.let { ((observedAt - it).coerceAtLeast(0L) / 1_000_000L) }
        val motion = readMotionContext(helper)
        val gate = modeLogGate.observe(
            propertyId = event.propertyId,
            fingerprint = "callback_unavailable|${event.status}|${event.areaId}|${event.reason}",
            nowNanos = observedAt,
        )
        if (!gate.shouldLog) return@synchronized
        AppLog.w(TAG, "vhal_sync source=vhal_callback trigger=$trigger " +
            "property_id=${propertyHex(event.propertyId)} raw=unavailable decoded=unavailable " +
            "status=${event.status ?: "unknown"} area=${event.areaId ?: "unknown"} " +
            "sample_ts_ns=${timestamp ?: "unavailable"} observed_ts_ns=$observedAt " +
            "age_ms=${ageMs ?: "unknown"} motion=${motion.state.name.lowercase()} " +
            "motion_age_ms=${motionAgeMs(motion, observedAt)} " +
            "speed=${motion.speed ?: "unavailable"} gear=${motion.gear ?: "unavailable"} " +
            "aggregation=${gate.kind.name.lowercase()} coalesced=${gate.suppressedCount} " +
            "result=skip reason=${event.reason} prefs=retained")
    }

    private fun syncModeObservation(
        context: Context,
        propertyId: Int,
        readback: VehicleModeReadback,
        storedMode: String?,
        source: String,
        trigger: String,
        eventTimestampNanos: Long?,
        observedAtNanos: Long,
        motion: MotionContext,
        callbackRawValue: Int? = null,
    ): Boolean {
        val mode = modeForPropertyValue(propertyId, readback.value)
        val decision = syncTracker.observe(
            propertyId = propertyId,
            rawValue = readback.value,
            decodedMode = mode,
            storedMode = storedMode,
            eventTimestampNanos = eventTimestampNanos,
            observedAtNanos = observedAtNanos,
            candidateTimestampNanos = readback.sampleTimestampNanos,
        )
        var persisted = false
        var persistenceConfirmed = false
        var result = "skip"
        var reason = decision.reason

        when (decision.action) {
            VehicleModeSyncTracker.Action.APPLY_VHAL -> {
                if (!readback.usable) {
                    reason = readback.errorCode ?: "invalid_vhal_readback"
                } else if (mode == null) {
                    reason = "unrecognized_vhal_raw"
                } else if (storedMode == mode) {
                    reason = "prefs_already_match_vhal"
                    result = "confirmed_unchanged"
                    persistenceConfirmed = true
                } else {
                    persisted = saveMode(
                        context,
                        keyForProperty(propertyId),
                        mode,
                        "vhal_${labelForProperty(propertyId)}",
                    )
                    persistenceConfirmed = persisted
                    result = if (persisted) "prefs_updated" else "prefs_write_failed"
                    if (!persisted) reason = "prefs_write_not_confirmed"
                }
            }
            VehicleModeSyncTracker.Action.APP_WRITE_CONFIRMED -> {
                if (!readback.usable || mode == null) {
                    reason = readback.errorCode ?: "invalid_app_write_confirmation"
                    result = "confirmation_rejected"
                } else if (storedMode == mode) {
                    reason = decision.reason
                    result = "app_write_confirmed"
                    persistenceConfirmed = true
                } else {
                    persisted = saveMode(
                        context,
                        keyForProperty(propertyId),
                        mode,
                        "app_confirmed_${labelForProperty(propertyId)}",
                    )
                    persistenceConfirmed = persisted
                    result = if (persisted) "app_write_confirmed" else "prefs_write_failed"
                    if (!persisted) reason = "prefs_write_not_confirmed"
                }
            }
            VehicleModeSyncTracker.Action.SKIP_UNCHANGED -> {
                reason = decision.reason
                persistenceConfirmed = readback.usable && mode != null && storedMode == mode
            }
            VehicleModeSyncTracker.Action.SKIP_APP_WRITE_PENDING -> {
                reason = decision.reason
            }
            VehicleModeSyncTracker.Action.SKIP_INVALID -> {
                reason = readback.errorCode ?: decision.reason
            }
            VehicleModeSyncTracker.Action.SKIP_STALE_SAMPLE -> {
                reason = decision.reason
            }
        }

        // Failed preference writes do not consume the VHAL sample: a later identical readback can
        // retry persistence. Invalid facts never commit, and expired stale facts only clear intent.
        syncTracker.acceptObservation(decision, persistenceConfirmed)

        val sampleTimestamp = readback.sampleTimestampNanos?.toString() ?: "unavailable"
        val readTimestamp = readback.readTimestampNanos?.toString() ?: "unavailable"
        val ageMs = readback.ageMillis?.toString() ?: "unknown"
        val callbackAgeMs = eventTimestampNanos?.let {
            ((observedAtNanos - it).coerceAtLeast(0L) / 1_000_000L)
        }
        val statusText = readback.errorCode ?: when (readback.status) {
            null -> "unknown"
            else -> "available_${readback.status}"
        }
        val confirmedAfter = when {
            persisted -> mode
            persistenceConfirmed -> mode ?: storedMode
            else -> storedMode
        }
        val fingerprint = listOf(
            source,
            trigger,
            decision.action.name,
            decision.origin,
            result,
            reason,
            statusText,
            readback.areaId,
            readback.rawValue,
            mode,
            storedMode,
            confirmedAfter,
        ).joinToString("|")
        val confirmationEvent = decision.action == VehicleModeSyncTracker.Action.APP_WRITE_CONFIRMED &&
            persistenceConfirmed
        val gate = modeLogGate.observe(
            propertyId = propertyId,
            fingerprint = fingerprint,
            nowNanos = observedAtNanos,
            force = persisted || confirmationEvent,
        )
        if (gate.shouldLog) {
            val operationId = decision.intentTimestampNanos?.let {
                modeOperationId(propertyId, it)
            } ?: "not_applicable"
            val message = "vhal_mode op_id=$operationId source=$source trigger=$trigger " +
                "property_id=${propertyHex(propertyId)} raw=${readback.rawValue ?: "unavailable"} " +
                "decoded=${mode ?: "unrecognized"} confirmed_before=${storedMode ?: "unknown"} " +
                "confirmed_after=${confirmedAfter ?: "unknown"} status=$statusText " +
                "area=${readback.areaId ?: "unknown"} " +
                "callback_raw=${callbackRawValue ?: "not_applicable"} " +
                "sample_ts_ns=$sampleTimestamp read_ts_ns=$readTimestamp " +
                "event_ts_ns=${eventTimestampNanos ?: "not_applicable"} " +
                "observed_ts_ns=$observedAtNanos age_ms=$ageMs " +
                "event_age_ms=${callbackAgeMs ?: "not_applicable"} " +
                "wall_ms=${System.currentTimeMillis()} motion=${motion.state.name.lowercase()} " +
                "motion_age_ms=${motionAgeMs(motion, observedAtNanos)} " +
                "speed=${motion.speed ?: "unavailable"} gear=${motion.gear ?: "unavailable"} " +
                "origin=${decision.origin} result=$result reason=$reason " +
                "prefs=${if (persisted) "updated" else "retained"} " +
                "aggregation=${gate.kind.name.lowercase()} coalesced=${gate.suppressedCount}"
            if (readback.errorCode != null || mode == null || result == "prefs_write_failed") {
                AppLog.w(TAG, message)
            } else {
                AppLog.i(TAG, message)
            }
        }
        return persisted
    }

    private fun logModeSkip(
        propertyId: Int,
        source: String,
        trigger: String,
        rawValue: Int?,
        decodedMode: String?,
        eventTimestampNanos: Long?,
        observedAtNanos: Long,
        motion: MotionContext,
        reason: String,
        status: Int?,
    ) {
        val gate = modeLogGate.observe(
            propertyId = propertyId,
            fingerprint = "callback_skip|$source|$trigger|$reason|$status|$rawValue|$decodedMode",
            nowNanos = observedAtNanos,
        )
        if (!gate.shouldLog) return
        val ageMs = eventTimestampNanos?.let {
            ((observedAtNanos - it).coerceAtLeast(0L) / 1_000_000L)
        }
        AppLog.w(TAG, "vhal_mode op_id=not_applicable source=$source trigger=$trigger " +
            "property_id=${propertyHex(propertyId)} raw=${rawValue ?: "unavailable"} " +
            "decoded=${decodedMode ?: "unrecognized"} status=${status ?: "available_or_unreported"} " +
            "sample_ts_ns=${eventTimestampNanos ?: "unavailable"} observed_ts_ns=$observedAtNanos " +
            "age_ms=${ageMs ?: "unknown"} wall_ms=${System.currentTimeMillis()} " +
            "motion=${motion.state.name.lowercase()} " +
            "motion_age_ms=${motionAgeMs(motion, observedAtNanos)} speed=${motion.speed ?: "unavailable"} " +
            "gear=${motion.gear ?: "unavailable"} aggregation=${gate.kind.name.lowercase()} " +
            "coalesced=${gate.suppressedCount} result=skip reason=$reason prefs=retained")
    }

    private fun logAppWrite(
        propertyId: Int,
        rawValue: Int,
        mode: String,
        intentAtNanos: Long,
        writeStartedAtNanos: Long,
        writeAccepted: Boolean,
        writeError: String?,
        confirmedBeforeMode: String?,
        confirmation: VehicleModeSyncTracker.Decision,
        observedAtNanos: Long,
        motion: MotionContext,
    ) {
        val writeDurationMs =
            (observedAtNanos - writeStartedAtNanos).coerceAtLeast(0L) / 1_000_000L
        val operationId = modeOperationId(propertyId, intentAtNanos)
        val result = if (writeAccepted) "write_accepted_awaiting_vhal" else "write_rejected"
        val reason = writeError?.let { "set_exception_$it" } ?: confirmation.reason
        val message = "mode_write op_id=$operationId source=app property_id=${propertyHex(propertyId)} " +
            "raw=$rawValue decoded=$mode intent_ts_ns=$intentAtNanos " +
            "confirmed_before=${confirmedBeforeMode ?: "unknown"} confirmed_after=${confirmedBeforeMode ?: "unknown"} " +
            "write_started_ts_ns=$writeStartedAtNanos observed_ts_ns=$observedAtNanos " +
            "write_duration_ms=$writeDurationMs wall_ms=${System.currentTimeMillis()} " +
            "write=${if (writeAccepted) "accepted" else "rejected"} " +
            "vehicle_confirmation=${if (writeAccepted) "pending" else "not_confirmed"} " +
            "readback=deferred readback_decoded=deferred write_error=${writeError ?: "none"} " +
            "motion=${motion.state.name.lowercase()} motion_age_ms=${motionAgeMs(motion, observedAtNanos)} " +
            "speed=${motion.speed ?: "unavailable"} gear=${motion.gear ?: "unavailable"} " +
            "result=$result reason=$reason prefs=retained"
        if (writeAccepted) AppLog.i(TAG, message) else AppLog.w(TAG, message)
    }

    private fun modeOperationId(propertyId: Int, intentTimestampNanos: Long): String =
        "mode-${propertyHex(propertyId).removePrefix("0x")}-${intentTimestampNanos}"

    private fun readLiveModes(helper: VehiclePropertyHelper): LiveModes = LiveModes(
        drive = VehicleModeReadback.from(
            helper.getVehicleIntPropertyReadback(Ex2Vehicle.DRIVE_MODE, 0),
            expectedAreaId = 0,
        ),
        recup = VehicleModeReadback.from(
            helper.getVehicleIntPropertyReadback(Ex2Vehicle.RECUP_MODE, 0),
            expectedAreaId = 0,
        ),
        motion = readMotionContext(helper),
    )

    private fun readMotionContext(helper: VehiclePropertyHelper): MotionContext {
        val speed = helper.getFloatPropertyOrNull(Ex2Vehicle.PERF_VEHICLE_SPEED, 0)
        val gear = readCurrentGear(helper)
        return MotionContext(
            speed = speed,
            gear = gear,
            state = VehicleModeModel.motionState(speed, gear),
            observedAtNanos = SystemClock.elapsedRealtimeNanos(),
        ).also { lastMotionContext = it }
    }

    private fun readCurrentGear(helper: VehiclePropertyHelper): Int? {
        val global = helper.getIntPropertyOrNull(Ex2Vehicle.CURRENT_GEAR, -1)
        val areaZero = helper.getIntPropertyOrNull(Ex2Vehicle.CURRENT_GEAR, 0)
        return listOfNotNull(global, areaZero)
            .firstOrNull { it == Ex2Vehicle.GEAR_PARK || it == Ex2Vehicle.GEAR_DRIVE }
            ?: listOfNotNull(global, areaZero).firstOrNull { it != 0 }
    }

    private fun storedModeForProperty(context: Context, propertyId: Int, migrateLegacy: Boolean): String? =
        when (propertyId) {
            Ex2Vehicle.DRIVE_MODE -> readDriveMode(context, migrateLegacy)
            Ex2Vehicle.RECUP_MODE -> readRecupMode(context, migrateLegacy)
            else -> null
        }

    private fun keyForProperty(propertyId: Int): String = when (propertyId) {
        Ex2Vehicle.DRIVE_MODE -> DRIVE_KEY
        Ex2Vehicle.RECUP_MODE -> RECUP_KEY
        else -> error("Unsupported vehicle mode property ${propertyHex(propertyId)}")
    }

    private fun labelForProperty(propertyId: Int): String = when (propertyId) {
        Ex2Vehicle.DRIVE_MODE -> "drive"
        Ex2Vehicle.RECUP_MODE -> "recup"
        else -> "unknown"
    }

    private fun modeForPropertyValue(propertyId: Int, rawValue: Int?): String? = when (propertyId) {
        Ex2Vehicle.DRIVE_MODE -> VehicleModeModel.driveModeForValue(rawValue)
        Ex2Vehicle.RECUP_MODE -> VehicleModeModel.recupModeForValue(rawValue)
        else -> null
    }

    private fun propertyHex(propertyId: Int): String =
        if (propertyId < 0) "unknown" else "0x${propertyId.toString(16).uppercase()}"

    private fun motionAgeMs(motion: MotionContext, observedAtNanos: Long): String =
        motion.observedAtNanos?.let {
            ((observedAtNanos - it).coerceAtLeast(0L) / 1_000_000L).toString()
        } ?: "unknown"

    private fun readDriveMode(context: Context, migrateLegacy: Boolean): String? =
        when (val current = readModeState(context, DRIVE_KEY)) {
            is Toggles45.Resolved.Value -> VehicleModeModel.normalizeDrive(current.v)
            Toggles45.Resolved.Deleted, Toggles45.Resolved.Conflict -> null
            Toggles45.Resolved.Unknown -> {
                val legacy = readMode(context, LEGACY_DRIVE_KEY, VehicleModeModel::normalizeDrive)
                if (legacy != null && migrateLegacy) {
                    val persisted = saveMode(context, DRIVE_KEY, legacy, "drive_migration")
                    AppLog.i(TAG, "migrate drive from=$LEGACY_DRIVE_KEY to=$DRIVE_KEY value=$legacy " +
                        "persisted=${if (persisted) "yes" else "no"}")
                }
                legacy
            }
        }

    private fun readRecupMode(context: Context, migrateLegacy: Boolean): String? =
        when (val current = readModeState(context, RECUP_KEY)) {
            is Toggles45.Resolved.Value -> VehicleModeModel.normalizeRecup(current.v)
            Toggles45.Resolved.Deleted, Toggles45.Resolved.Conflict -> null
            Toggles45.Resolved.Unknown -> {
                val legacy = readMode(context, LEGACY_RECUP_KEY, VehicleModeModel::normalizeRecup)
                if (legacy != null && migrateLegacy) {
                    val persisted = saveMode(context, RECUP_KEY, legacy, "recup_migration")
                    AppLog.i(TAG, "migrate recup from=$LEGACY_RECUP_KEY to=$RECUP_KEY value=$legacy " +
                        "persisted=${if (persisted) "yes" else "no"}")
                }
                legacy
            }
        }

    private fun readMode(
        context: Context,
        key: String,
        normalize: (String?) -> String?,
    ): String? = when (val read = readModeState(context, key)) {
        is Toggles45.Resolved.Value -> normalize(read.v)
        Toggles45.Resolved.Deleted, Toggles45.Resolved.Conflict, Toggles45.Resolved.Unknown -> null
    }

    private fun readModeState(context: Context, key: String): Toggles45.Resolved<String> =
        runCatching { Prefs2.readString(context, key) }
            .onFailure { AppLog.w(TAG, "read key=$key failed: ${it.javaClass.simpleName}") }
            .getOrDefault(Toggles45.Resolved.Unknown)

    private fun saveMode(context: Context, key: String, value: String, label: String): Boolean {
        val saved = runCatching { Prefs2.putString(context, key, value) }.getOrDefault(false)
        if (!saved) AppLog.w(TAG, "save mode=$label value=$value persisted=no")
        else AppLog.i(TAG, "save mode=$label value=$value persisted=yes")
        return saved
    }

    private const val TAG = "CENTRAL_VehicleModes"
}
