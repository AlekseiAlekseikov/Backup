package com.example.voiceapp3.handlers

import android.content.Context
import android.os.SystemClock
import com.example.voiceapp3.car.Ex2Vehicle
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
        val driveValue: Int?,
        val recupValue: Int?,
        val motion: MotionContext,
    )

    /** Serializes app commands, callbacks, and polling observations into one decision stream. */
    private val applyLock = Any()
    private val syncTracker = VehicleModeSyncTracker()
    private val lastSkipLogAtNanos = mutableMapOf<String, Long>()
    private var lastMotionContext = MotionContext(null, null, VehicleModeModel.MotionState.UNKNOWN, null)

    fun savedDrive(context: Context): String? = readDriveMode(context, migrateLegacy = false)

    fun savedRecup(context: Context): String? = readRecupMode(context, migrateLegacy = false)

    /**
     * Persist an explicit app choice before writing the VHAL. A short in-memory intent marker
     * protects that write from an old readback; a newer external VHAL event or a later poll wins.
     */
    fun selectDrive(context: Context, helper: VehiclePropertyHelper, raw: String): Boolean {
        val mode = VehicleModeModel.normalizeDrive(raw) ?: return false
        synchronized(applyLock) {
            val value = VehicleModeModel.driveValue(mode) ?: return false
            val intentAt = SystemClock.elapsedRealtimeNanos()
            if (!saveMode(context, DRIVE_KEY, mode, "drive")) {
                logAppWrite(
                    propertyId = Ex2Vehicle.DRIVE_MODE,
                    rawValue = value,
                    mode = mode,
                    intentAtNanos = intentAt,
                    writeAccepted = false,
                    readback = null,
                    readbackAttempted = false,
                    confirmation = VehicleModeSyncTracker.Decision(
                        VehicleModeSyncTracker.Action.SKIP_INVALID,
                        "selection_not_persisted",
                        "app",
                    ),
                    observedAtNanos = intentAt,
                    motion = lastMotionContext,
                )
                return false
            }
            syncTracker.recordAppIntent(Ex2Vehicle.DRIVE_MODE, value, mode, intentAt)
            val written = Ex2Vehicle.setInt(helper, Ex2Vehicle.DRIVE_MODE, 0, value)
            val observedAt = SystemClock.elapsedRealtimeNanos()
            val confirmation = syncTracker.completeAppWrite(
                propertyId = Ex2Vehicle.DRIVE_MODE,
                expectedRawValue = value,
                writeAccepted = written,
                readbackRawValue = null,
                observedAtNanos = observedAt,
            )
            logAppWrite(
                propertyId = Ex2Vehicle.DRIVE_MODE,
                rawValue = value,
                mode = mode,
                intentAtNanos = intentAt,
                writeAccepted = written,
                readback = null,
                readbackAttempted = false,
                confirmation = confirmation,
                observedAtNanos = observedAt,
                motion = lastMotionContext,
            )
            return written
        }
    }

    fun selectRecup(context: Context, helper: VehiclePropertyHelper, raw: String): Boolean {
        val mode = VehicleModeModel.normalizeRecup(raw) ?: return false
        synchronized(applyLock) {
            val value = VehicleModeModel.recupValue(mode) ?: return false
            val intentAt = SystemClock.elapsedRealtimeNanos()
            if (!saveMode(context, RECUP_KEY, mode, "recup")) {
                logAppWrite(
                    propertyId = Ex2Vehicle.RECUP_MODE,
                    rawValue = value,
                    mode = mode,
                    intentAtNanos = intentAt,
                    writeAccepted = false,
                    readback = null,
                    readbackAttempted = false,
                    confirmation = VehicleModeSyncTracker.Decision(
                        VehicleModeSyncTracker.Action.SKIP_INVALID,
                        "selection_not_persisted",
                        "app",
                    ),
                    observedAtNanos = intentAt,
                    motion = lastMotionContext,
                )
                return false
            }
            syncTracker.recordAppIntent(Ex2Vehicle.RECUP_MODE, value, mode, intentAt)
            val written = Ex2Vehicle.setInt(helper, Ex2Vehicle.RECUP_MODE, 0, value)
            val observedAt = SystemClock.elapsedRealtimeNanos()
            val confirmation = syncTracker.completeAppWrite(
                propertyId = Ex2Vehicle.RECUP_MODE,
                expectedRawValue = value,
                writeAccepted = written,
                readbackRawValue = null,
                observedAtNanos = observedAt,
            )
            logAppWrite(
                propertyId = Ex2Vehicle.RECUP_MODE,
                rawValue = value,
                mode = mode,
                intentAtNanos = intentAt,
                writeAccepted = written,
                readback = null,
                readbackAttempted = false,
                confirmation = confirmation,
                observedAtNanos = observedAt,
                motion = lastMotionContext,
            )
            return written
        }
    }

    /** Confirm the command handler's existing single readback without issuing another VHAL call. */
    fun syncAppModeReadback(
        context: Context,
        propertyId: Int,
        rawValue: Int?,
        trigger: String,
    ): Boolean = synchronized(applyLock) {
        val observedAt = SystemClock.elapsedRealtimeNanos()
        val mode = modeForPropertyValue(propertyId, rawValue)
        syncModeObservation(
            context = context,
            propertyId = propertyId,
            rawValue = rawValue,
            storedMode = storedModeForProperty(context, propertyId, migrateLegacy = mode == null),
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
            rawValue = live.driveValue,
            storedMode = readDriveMode(context, migrateLegacy = live.driveValue == null ||
                VehicleModeModel.driveModeForValue(live.driveValue) == null),
            source = "vhal_poll",
            trigger = trigger,
            eventTimestampNanos = null,
            observedAtNanos = observedAt,
            motion = live.motion,
        )
        val recupUpdated = syncModeObservation(
            context = context,
            propertyId = Ex2Vehicle.RECUP_MODE,
            rawValue = live.recupValue,
            storedMode = readRecupMode(context, migrateLegacy = live.recupValue == null ||
                VehicleModeModel.recupModeForValue(live.recupValue) == null),
            source = "vhal_poll",
            trigger = trigger,
            eventTimestampNanos = null,
            observedAtNanos = observedAt,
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
        val now = SystemClock.elapsedRealtimeNanos()
        val callbackMode = modeForPropertyValue(event.propertyId, event.rawValue)
        if (callbackMode == null) {
            logModeSkip(
                propertyId = event.propertyId,
                source = "vhal_callback",
                trigger = trigger,
                rawValue = event.rawValue,
                decodedMode = null,
                eventTimestampNanos = event.timestampNanos,
                observedAtNanos = now,
                motion = readMotionContext(helper),
                reason = "unrecognized_callback_raw",
                status = null,
            )
            return@synchronized false
        }

        val readback = helper.getIntPropertyOrNull(event.propertyId, 0)
        if (readback == null) {
            logModeSkip(
                propertyId = event.propertyId,
                source = "vhal_callback",
                trigger = trigger,
                rawValue = event.rawValue,
                decodedMode = callbackMode,
                eventTimestampNanos = event.timestampNanos,
                observedAtNanos = SystemClock.elapsedRealtimeNanos(),
                motion = readMotionContext(helper),
                reason = "callback_readback_unavailable",
                status = null,
            )
            return@synchronized false
        }

        val readbackMode = modeForPropertyValue(event.propertyId, readback)
        val currentAt = SystemClock.elapsedRealtimeNanos()
        val isSameSample = readback == event.rawValue
        val source = if (isSameSample) "vhal_callback" else "vhal_callback_readback"
        val stored = storedModeForProperty(
            context,
            event.propertyId,
            migrateLegacy = readbackMode == null,
        )
        syncModeObservation(
            context = context,
            propertyId = event.propertyId,
            rawValue = readback,
            storedMode = stored,
            source = source,
            trigger = trigger,
            // The event timestamp orders the callback against app intent; when the readback differs,
            // its local read time—not the callback payload's timestamp—timestamps the candidate.
            eventTimestampNanos = event.timestampNanos,
            observedAtNanos = currentAt,
            motion = readMotionContext(helper),
            callbackRawValue = event.rawValue.takeIf { !isSameSample },
            sampleTimestampNanos = if (isSameSample) event.timestampNanos else currentAt,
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
        val key = "${event.propertyId}:callback_unavailable:${event.reason}"
        if (shouldLogSkip(key, observedAt)) {
            AppLog.w(TAG, "vhal_sync source=vhal_callback trigger=$trigger " +
                "property_id=${propertyHex(event.propertyId)} raw=unavailable decoded=unavailable " +
                "status=${event.status ?: "unknown"} area=${event.areaId ?: "unknown"} " +
                "sample_ts_ns=${timestamp ?: "unavailable"} observed_ts_ns=$observedAt " +
                "age_ms=${ageMs ?: "unknown"} motion=${motion.state.name.lowercase()} " +
                "motion_age_ms=${motionAgeMs(motion, observedAt)} " +
                "speed=${motion.speed ?: "unavailable"} gear=${motion.gear ?: "unavailable"} " +
                "result=skip reason=${event.reason};prefs=retained")
        }
    }

    private fun syncModeObservation(
        context: Context,
        propertyId: Int,
        rawValue: Int?,
        storedMode: String?,
        source: String,
        trigger: String,
        eventTimestampNanos: Long?,
        observedAtNanos: Long,
        motion: MotionContext,
        callbackRawValue: Int? = null,
        sampleTimestampNanos: Long? = null,
    ): Boolean {
        val mode = modeForPropertyValue(propertyId, rawValue)
        val decision = syncTracker.observe(
            propertyId = propertyId,
            rawValue = rawValue,
            decodedMode = mode,
            storedMode = storedMode,
            eventTimestampNanos = eventTimestampNanos,
            observedAtNanos = observedAtNanos,
            candidateTimestampNanos = sampleTimestampNanos,
        )
        var persisted = false
        var result = "skip"
        var reason = decision.reason

        when (decision.action) {
            VehicleModeSyncTracker.Action.APPLY_VHAL -> {
                if (mode == null) {
                    reason = "unrecognized_vhal_raw"
                } else if (storedMode == mode) {
                    reason = "prefs_already_match_vhal"
                } else {
                    persisted = saveMode(
                        context,
                        keyForProperty(propertyId),
                        mode,
                        "vhal_${labelForProperty(propertyId)}",
                    )
                    result = if (persisted) "prefs_updated" else "prefs_write_failed"
                    if (!persisted) reason = "prefs_write_not_confirmed"
                }
            }
            VehicleModeSyncTracker.Action.APP_WRITE_CONFIRMED -> {
                result = "app_write_confirmed"
            }
            VehicleModeSyncTracker.Action.SKIP_UNCHANGED -> {
                reason = "prefs_already_match_vhal"
            }
            VehicleModeSyncTracker.Action.SKIP_APP_WRITE_PENDING -> {
                reason = decision.reason
            }
            VehicleModeSyncTracker.Action.SKIP_INVALID -> {
                reason = decision.reason
            }
            VehicleModeSyncTracker.Action.SKIP_STALE_CALLBACK -> {
                reason = decision.reason
            }
        }

        val sampleTimestamp = sampleTimestampNanos ?: eventTimestampNanos ?: observedAtNanos
        val ageMs = ((observedAtNanos - sampleTimestamp).coerceAtLeast(0L) / 1_000_000L)
        val callbackAgeMs = eventTimestampNanos?.let {
            ((observedAtNanos - it).coerceAtLeast(0L) / 1_000_000L)
        }
        val key = "$propertyId:${decision.action}:$reason"
        val important = persisted || result == "app_write_confirmed" ||
            decision.action == VehicleModeSyncTracker.Action.APPLY_VHAL
        if (important || source.startsWith("vhal_callback") || shouldLogSkip(key, observedAtNanos)) {
            AppLog.i(TAG, "vhal_mode source=$source trigger=$trigger " +
                "property_id=${propertyHex(propertyId)} raw=${rawValue ?: "unavailable"} " +
                "decoded=${mode ?: "unrecognized"} " +
                "callback_raw=${callbackRawValue ?: "not_applicable"} " +
                "sample_ts_ns=$sampleTimestamp event_ts_ns=${eventTimestampNanos ?: "not_applicable"} " +
                "observed_ts_ns=$observedAtNanos age_ms=$ageMs " +
                "event_age_ms=${callbackAgeMs ?: "not_applicable"} " +
                "wall_ms=${System.currentTimeMillis()} motion=${motion.state.name.lowercase()} " +
                "motion_age_ms=${motionAgeMs(motion, observedAtNanos)} " +
                "speed=${motion.speed ?: "unavailable"} gear=${motion.gear ?: "unavailable"} " +
                "origin=${decision.origin} result=$result reason=$reason " +
                "prefs=${if (persisted) "updated" else "retained"}")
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
        val key = "$propertyId:callback_skip:$reason"
        if (!shouldLogSkip(key, observedAtNanos)) return
        val ageMs = eventTimestampNanos?.let {
            ((observedAtNanos - it).coerceAtLeast(0L) / 1_000_000L)
        }
        AppLog.w(TAG, "vhal_mode source=$source trigger=$trigger " +
            "property_id=${propertyHex(propertyId)} raw=${rawValue ?: "unavailable"} " +
            "decoded=${decodedMode ?: "unrecognized"} status=${status ?: "available_or_unreported"} " +
            "sample_ts_ns=${eventTimestampNanos ?: "unavailable"} observed_ts_ns=$observedAtNanos " +
            "age_ms=${ageMs ?: "unknown"} wall_ms=${System.currentTimeMillis()} " +
            "motion=${motion.state.name.lowercase()} " +
            "motion_age_ms=${motionAgeMs(motion, observedAtNanos)} speed=${motion.speed ?: "unavailable"} " +
            "gear=${motion.gear ?: "unavailable"} result=skip reason=$reason;prefs=retained")
    }

    private fun logAppWrite(
        propertyId: Int,
        rawValue: Int,
        mode: String,
        intentAtNanos: Long,
        writeAccepted: Boolean,
        readback: Int?,
        readbackAttempted: Boolean,
        confirmation: VehicleModeSyncTracker.Decision,
        observedAtNanos: Long,
        motion: MotionContext,
    ) {
        val readbackMode = modeForPropertyValue(propertyId, readback)
        val readbackLabel = when {
            !readbackAttempted -> "deferred"
            readback == null -> "unavailable"
            else -> readback.toString()
        }
        val readbackDecoded = if (readbackAttempted) readbackMode ?: "unrecognized" else "deferred"
        val writeResult = when {
            confirmation.reason == "selection_not_persisted" -> "not_attempted"
            writeAccepted -> "accepted"
            else -> "failed"
        }
        AppLog.i(TAG, "mode_write source=app property_id=${propertyHex(propertyId)} " +
            "raw=$rawValue decoded=$mode intent_ts_ns=$intentAtNanos " +
            "sample_ts_ns=$observedAtNanos age_ms=0 wall_ms=${System.currentTimeMillis()} " +
            "write=$writeResult " +
            "readback=$readbackLabel readback_decoded=$readbackDecoded " +
            "motion=${motion.state.name.lowercase()} motion_age_ms=${motionAgeMs(motion, observedAtNanos)} " +
            "speed=${motion.speed ?: "unavailable"} gear=${motion.gear ?: "unavailable"} " +
            "result=${confirmation.action.name.lowercase()} reason=${confirmation.reason}")
    }

    private fun readLiveModes(helper: VehiclePropertyHelper): LiveModes = LiveModes(
        driveValue = helper.getIntPropertyOrNull(Ex2Vehicle.DRIVE_MODE, 0),
        recupValue = helper.getIntPropertyOrNull(Ex2Vehicle.RECUP_MODE, 0),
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

    private fun shouldLogSkip(key: String, nowNanos: Long): Boolean {
        val last = lastSkipLogAtNanos[key]
        if (last != null && nowNanos - last < SKIP_LOG_INTERVAL_NANOS) return false
        lastSkipLogAtNanos[key] = nowNanos
        return true
    }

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

    private const val SKIP_LOG_INTERVAL_NANOS = 10_000_000_000L
    private const val TAG = "CENTRAL_VehicleModes"
}
