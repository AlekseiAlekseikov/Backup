package com.example.voiceapp3.handlers

import android.content.Context
import com.example.voiceapp3.car.Ex2Vehicle
import com.example.voiceapp3.car.VehiclePropertyHelper
import com.example.voiceapp3.tools.AppLog
import com.example.voiceapp3.tools.Prefs2
import com.example.voiceapp3.tools.Toggles45

/** Durable owner selections for the two VHAL modes reset by parking/wake. */
internal object VehicleModePreferences {
    const val DRIVE_KEY = "vehicle_mode"
    const val RECUP_KEY = "recuperation_mode"
    private const val LEGACY_DRIVE_KEY = "vehicle_drive_mode_selected"
    private const val LEGACY_RECUP_KEY = "vehicle_recup_mode_selected"

    data class RestoreReport(
        val retryDrive: String? = null,
        val retryRecup: String? = null,
    ) {
        val retryNeeded: Boolean get() = retryDrive != null || retryRecup != null
    }

    private data class LiveModes(
        val driveValue: Int?,
        val driveMode: String?,
        val recupValue: Int?,
        val recupMode: String?,
        val speed: Float?,
        val gear: Int?,
        val motion: VehicleModeModel.MotionState,
    ) {
        val liveState: String
            get() = when {
                driveValue != null && recupValue != null -> "confirmed"
                driveValue != null || recupValue != null -> "partial"
                else -> "unavailable"
            }

        val summary: String
            get() = "$liveState(drive=${driveMode ?: driveValue?.let { "unknown($it)" } ?: "unavailable"}," +
                "recup=${recupMode ?: recupValue?.let { "unknown($it)" } ?: "unavailable"}," +
                "motion=${motion.name.lowercase()})"
    }

    /** Serializes lifecycle restoration with a new selection so an old restore cannot win. */
    private val applyLock = Any()

    fun savedDrive(context: Context): String? = readDriveMode(context, migrateLegacy = false)

    fun savedRecup(context: Context): String? = readRecupMode(context, migrateLegacy = false)

    /** Save the owner's choice before touching VHAL; failed VHAL writes remain eligible for retry. */
    fun selectDrive(context: Context, helper: VehiclePropertyHelper, raw: String): Boolean {
        val mode = VehicleModeModel.normalizeDrive(raw) ?: return false
        synchronized(applyLock) {
            if (!saveMode(context, DRIVE_KEY, mode, "drive")) {
                AppLog.w(TAG, "select drive=$mode aborted reason=selection_not_persisted")
                return false
            }
            val value = VehicleModeModel.driveValue(mode) ?: return false
            val written = Ex2Vehicle.setInt(helper, Ex2Vehicle.DRIVE_MODE, 0, value)
            AppLog.i(TAG, "select drive=$mode persisted=yes vhal_write=${if (written) "ok" else "failed"}")
            return written
        }
    }

    /** Save the owner's choice before touching VHAL; failed VHAL writes remain eligible for retry. */
    fun selectRecup(context: Context, helper: VehiclePropertyHelper, raw: String): Boolean {
        val mode = VehicleModeModel.normalizeRecup(raw) ?: return false
        synchronized(applyLock) {
            if (!saveMode(context, RECUP_KEY, mode, "recup")) {
                AppLog.w(TAG, "select recup=$mode aborted reason=selection_not_persisted")
                return false
            }
            val value = VehicleModeModel.recupValue(mode) ?: return false
            val written = Ex2Vehicle.setInt(helper, Ex2Vehicle.RECUP_MODE, 0, value)
            AppLog.i(TAG, "select recup=$mode persisted=yes vhal_write=${if (written) "ok" else "failed"}")
            return written
        }
    }

    /** Restore saved selections while parked; when driving, the live VHAL becomes authoritative. */
    fun restoreSaved(
        context: Context,
        helper: VehiclePropertyHelper,
        trigger: String = "restore_saved",
    ): RestoreReport = synchronized(applyLock) {
        reconcileModes(context, helper, trigger, verifyAtWake = false)
    }

    /**
     * Re-check both modes after the car's wake initialization settles. A moving vehicle is never
     * overwritten from stale prefs: its confirmed VHAL values are synced back instead.
     */
    fun restoreModesAfterWake(
        context: Context,
        helper: VehiclePropertyHelper,
        trigger: String,
    ): RestoreReport = synchronized(applyLock) {
        reconcileModes(context, helper, trigger, verifyAtWake = true)
    }

    /** Periodic reverse sync; only a moving/Drive vehicle may replace an existing saved choice. */
    fun syncLiveModesFromVhal(
        context: Context,
        helper: VehiclePropertyHelper,
        trigger: String,
    ): Boolean = synchronized(applyLock) {
        val live = readLiveModes(helper)
        if (live.motion != VehicleModeModel.MotionState.MOVING) {
            AppLog.i(TAG, "vhal_sync trigger=$trigger action=skip motion=${live.motion.name.lowercase()} " +
                "live_state=${live.summary}")
            return@synchronized false
        }
        syncModesFromVhal(context, live, trigger)
    }

    /**
     * A wake checkpoint reads both directions before acting. Parked/zero-speed VHAL resets restore
     * saved prefs; once the vehicle is in Drive or has non-zero speed, current system choices win.
     */
    private fun reconcileModes(
        context: Context,
        helper: VehiclePropertyHelper,
        trigger: String,
        verifyAtWake: Boolean,
    ): RestoreReport {
        val live = readLiveModes(helper)
        when (live.motion) {
            VehicleModeModel.MotionState.MOVING -> {
                syncModesFromVhal(context, live, trigger)
                AppLog.i(TAG, "mode_reconcile trigger=$trigger action=vhal_to_prefs " +
                    "motion=moving live_state=${live.summary}")
                return RestoreReport()
            }
            VehicleModeModel.MotionState.UNKNOWN -> {
                AppLog.w(TAG, "mode_reconcile trigger=$trigger action=skip reason=motion_unknown " +
                    "live_state=${live.summary}")
                return RestoreReport()
            }
            VehicleModeModel.MotionState.STATIONARY -> {
                // A parked VHAL value may be a controller reset; preserve confirmed prefs below.
            }
        }

        val plan = VehicleModeModel.restorePlan(
            readDriveMode(context, migrateLegacy = true),
            readRecupMode(context, migrateLegacy = true),
        )
        if (plan.isEmpty) {
            AppLog.i(TAG, "mode_reconcile trigger=$trigger action=none reason=no_confirmed_selection " +
                "motion=stationary live_state=${live.summary}")
            return RestoreReport()
        }
        return if (verifyAtWake) {
            applyAfterWake(plan, helper, trigger)
        } else {
            apply(plan, helper, trigger)
        }
    }

    /** Save only valid VHAL modes; unchanged prefs do not get a new revision or backup write. */
    private fun syncModesFromVhal(
        context: Context,
        live: LiveModes,
        trigger: String,
    ): Boolean {
        val driveStored = savedDrive(context)
        val recupStored = savedRecup(context)
        val driveSaved = syncModeFromVhal(
            context, DRIVE_KEY, "drive", driveStored, live.driveMode, trigger,
        )
        val recupSaved = syncModeFromVhal(
            context, RECUP_KEY, "recup", recupStored, live.recupMode, trigger,
        )
        val updated = listOfNotNull(
            "drive".takeIf { driveSaved },
            "recup".takeIf { recupSaved },
        ).ifEmpty { listOf("none") }.joinToString(",")
        AppLog.i(TAG, "vhal_sync trigger=$trigger motion=${live.motion.name.lowercase()} " +
            "drive=${live.driveMode ?: "unrecognized"} recup=${live.recupMode ?: "unrecognized"} " +
            "prefs_updated=$updated live_state=${live.summary}")
        return driveSaved || recupSaved
    }

    private fun syncModeFromVhal(
        context: Context,
        key: String,
        label: String,
        stored: String?,
        liveMode: String?,
        trigger: String,
    ): Boolean {
        if (liveMode == null || stored == liveMode) return false
        val persisted = saveMode(context, key, liveMode, "vhal_$label")
        AppLog.i(TAG, "vhal_to_prefs trigger=$trigger mode=$label old=${stored ?: "none"} " +
            "new=$liveMode persisted=${if (persisted) "yes" else "no"}")
        return persisted
    }

    private fun readLiveModes(helper: VehiclePropertyHelper): LiveModes {
        val driveValue = helper.getIntPropertyOrNull(Ex2Vehicle.DRIVE_MODE, 0)
        val recupValue = helper.getIntPropertyOrNull(Ex2Vehicle.RECUP_MODE, 0)
        val speed = helper.getFloatPropertyOrNull(Ex2Vehicle.PERF_VEHICLE_SPEED, 0)
        val gear = readCurrentGear(helper)
        val live = LiveModes(
            driveValue = driveValue,
            driveMode = VehicleModeModel.driveModeForValue(driveValue),
            recupValue = recupValue,
            recupMode = VehicleModeModel.recupModeForValue(recupValue),
            speed = speed,
            gear = gear,
            motion = VehicleModeModel.motionState(speed, gear),
        )
        AppLog.i(TAG, "vhal_read DRIVE_MODE=0x214020D5 raw=${driveValue ?: "unavailable"} " +
            "mode=${live.driveMode ?: "unrecognized"} RECUP_MODE=0x2140A6F3 " +
            "raw=${recupValue ?: "unavailable"} mode=${live.recupMode ?: "unrecognized"} " +
            "PERF_VEHICLE_SPEED=${speed ?: "unavailable"} CURRENT_GEAR=${gear ?: "unavailable"} " +
            "motion=${live.motion.name.lowercase()} live_state=${live.summary}")
        return live
    }

    private fun readCurrentGear(helper: VehiclePropertyHelper): Int? {
        val global = helper.getIntPropertyOrNull(Ex2Vehicle.CURRENT_GEAR, -1)
        val areaZero = helper.getIntPropertyOrNull(Ex2Vehicle.CURRENT_GEAR, 0)
        return listOfNotNull(global, areaZero).firstOrNull { it == Ex2Vehicle.GEAR_PARK || it == Ex2Vehicle.GEAR_DRIVE }
            ?: listOfNotNull(global, areaZero).firstOrNull { it != 0 }
    }

    private fun applyAfterWake(
        plan: VehicleModeModel.RestorePlan,
        helper: VehiclePropertyHelper,
        trigger: String,
    ): RestoreReport {
        val retryDrive = plan.drive?.let { mode ->
            VehicleModeModel.driveValue(mode)?.let { expected ->
                restoreModeAfterWake(helper, trigger, "drive", mode, Ex2Vehicle.DRIVE_MODE, expected)
            }
        }
        val retryRecup = plan.recup?.let { mode ->
            VehicleModeModel.recupValue(mode)?.let { expected ->
                restoreModeAfterWake(helper, trigger, "recup", mode, Ex2Vehicle.RECUP_MODE, expected)
            }
        }
        val live = readLiveModes(helper)
        AppLog.i(TAG, "wake_restore trigger=$trigger readback live_state=${live.summary}")
        return RestoreReport(retryDrive = retryDrive, retryRecup = retryRecup)
    }

    /** Return the saved mode for another checkpoint unless a live read confirms the exact value. */
    private fun restoreModeAfterWake(
        helper: VehiclePropertyHelper,
        trigger: String,
        label: String,
        mode: String,
        propertyId: Int,
        expected: Int,
    ): String? {
        val before = helper.getIntPropertyOrNull(propertyId, 0)
        if (before == expected) {
            AppLog.i(TAG, "wake_restore trigger=$trigger mode=$label:$mode actual=$before " +
                "expected=$expected action=already_confirmed")
            return null
        }

        val written = Ex2Vehicle.setInt(helper, propertyId, 0, expected)
        val after = helper.getIntPropertyOrNull(propertyId, 0)
        // A false set result can race a controller that applied the value independently; the live
        // property is authoritative. Conversely, a successful set with stale readback is not done.
        val confirmed = after == expected
        AppLog.i(TAG, "wake_restore trigger=$trigger mode=$label:$mode " +
            "before=${before ?: "unavailable"} expected=$expected " +
            "write=${if (written) "ok" else "failed"} readback=${after ?: "unavailable"} " +
            "result=${if (confirmed) "confirmed" else "retry"}")
        return mode.takeIf { !confirmed }
    }

    /** Retry failed writes only while the owner's stored selection still matches the failed value. */
    fun retryFailed(
        context: Context,
        helper: VehiclePropertyHelper,
        drive: String?,
        recup: String?,
    ): RestoreReport = synchronized(applyLock) {
        val live = readLiveModes(helper)
        if (live.motion == VehicleModeModel.MotionState.MOVING) {
            syncModesFromVhal(context, live, "restore_retry")
            AppLog.i(TAG, "restore retry=skip reason=vehicle_moving live_state=${live.summary}")
            return@synchronized RestoreReport()
        }
        if (live.motion == VehicleModeModel.MotionState.UNKNOWN) {
            AppLog.i(TAG, "restore retry=skip reason=motion_unknown live_state=${live.summary}")
            return@synchronized RestoreReport()
        }
        val current = VehicleModeModel.restorePlan(savedDrive(context), savedRecup(context))
        val plan = VehicleModeModel.restorePlan(
            drive = drive?.takeIf { it == current.drive },
            recup = recup?.takeIf { it == current.recup },
        )
        if (plan.isEmpty) {
            AppLog.i(TAG, "restore retry=skip reason=selection_changed_or_no_pending_mode")
            RestoreReport()
        } else {
            apply(plan, helper, "restore_retry")
        }
    }

    private fun apply(
        plan: VehicleModeModel.RestorePlan,
        helper: VehiclePropertyHelper,
        trigger: String,
    ): RestoreReport {
        val driveWritten = plan.drive?.let { mode ->
            VehicleModeModel.driveValue(mode)?.let { value ->
                Ex2Vehicle.setInt(helper, Ex2Vehicle.DRIVE_MODE, 0, value)
            }
        }
        val recupWritten = plan.recup?.let { mode ->
            VehicleModeModel.recupValue(mode)?.let { value ->
                Ex2Vehicle.setInt(helper, Ex2Vehicle.RECUP_MODE, 0, value)
            }
        }
        val live = readLiveModes(helper)
        val driveConfirmed = plan.drive?.let { mode ->
            live.driveValue == VehicleModeModel.driveValue(mode)
        } ?: false
        val recupConfirmed = plan.recup?.let { mode ->
            live.recupValue == VehicleModeModel.recupValue(mode)
        } ?: false
        val driveStatus = restoreStatus(driveWritten, driveConfirmed)
        val recupStatus = restoreStatus(recupWritten, recupConfirmed)
        AppLog.i(TAG, "restore_request trigger=$trigger drive=${plan.drive ?: "none"}:$driveStatus " +
            "recup=${plan.recup ?: "none"}:$recupStatus live_state=${live.summary}")
        return RestoreReport(
            retryDrive = plan.drive?.takeIf { !driveConfirmed },
            retryRecup = plan.recup?.takeIf { !recupConfirmed },
        )
    }

    private fun restoreStatus(written: Boolean?, confirmed: Boolean): String = when {
        written == null -> "skip"
        confirmed && written == true -> "write_ok+confirmed"
        confirmed -> "readback_confirmed"
        written == true -> "accepted_unconfirmed"
        else -> "write_failed_unconfirmed"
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

    private const val TAG = "CENTRAL_VehicleModes"
}
