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

    /** Restore only selections that were actually saved; absence/conflict never becomes a default. */
    fun restoreSaved(context: Context, helper: VehiclePropertyHelper): RestoreReport =
        synchronized(applyLock) {
            val plan = VehicleModeModel.restorePlan(
                readDriveMode(context, migrateLegacy = true),
                readRecupMode(context, migrateLegacy = true)
            )
            if (plan.isEmpty) {
                AppLog.i(TAG, "restore action=none reason=no_confirmed_selection")
                RestoreReport()
            } else {
                apply(plan, helper)
            }
        }

    /**
     * Re-check both saved modes after the car's wake/ignition initialization settles.
     *
     * The first VHAL write can be accepted at SCREEN_ON and then be overwritten by a vehicle
     * controller later in its wake sequence. Each delayed checkpoint reads the latest saved owner
     * choices, compares both live VHAL values, and reapplies only mismatches. A mode is confirmed
     * only by a matching VHAL readback, never by the write call alone.
     */
    fun restoreModesAfterWake(
        context: Context,
        helper: VehiclePropertyHelper,
        trigger: String,
    ): RestoreReport = synchronized(applyLock) {
        val plan = VehicleModeModel.restorePlan(
            readDriveMode(context, migrateLegacy = true),
            readRecupMode(context, migrateLegacy = true),
        )
        if (plan.isEmpty) {
            AppLog.i(TAG, "wake_restore trigger=$trigger action=skip reason=no_confirmed_selection")
            return@synchronized RestoreReport()
        }

        val retryDrive = plan.drive?.let { mode ->
            VehicleModeModel.driveValue(mode)?.let { expected ->
                restoreModeAfterWake(
                    helper = helper,
                    trigger = trigger,
                    label = "drive",
                    mode = mode,
                    propertyId = Ex2Vehicle.DRIVE_MODE,
                    expected = expected,
                )
            }
        }
        val retryRecup = plan.recup?.let { mode ->
            VehicleModeModel.recupValue(mode)?.let { expected ->
                restoreModeAfterWake(
                    helper = helper,
                    trigger = trigger,
                    label = "recup",
                    mode = mode,
                    propertyId = Ex2Vehicle.RECUP_MODE,
                    expected = expected,
                )
            }
        }
        RestoreReport(retryDrive = retryDrive, retryRecup = retryRecup)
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
        val before = Ex2Vehicle.getInt(helper, propertyId, 0)
        if (before == expected) {
            AppLog.i(TAG, "wake_restore trigger=$trigger mode=$label:$mode actual=$before " +
                "expected=$expected action=already_confirmed")
            return null
        }

        val written = Ex2Vehicle.setInt(helper, propertyId, 0, expected)
        val after = Ex2Vehicle.getInt(helper, propertyId, 0)
        // A false set result can race a controller that applied the value independently; the live
        // property is authoritative. Conversely, a successful set with stale readback is not done.
        val confirmed = after == expected
        AppLog.i(TAG, "wake_restore trigger=$trigger mode=$label:$mode before=$before expected=$expected " +
            "write=${if (written) "ok" else "failed"} readback=$after " +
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
        val current = VehicleModeModel.restorePlan(savedDrive(context), savedRecup(context))
        val plan = VehicleModeModel.restorePlan(
            drive = drive?.takeIf { it == current.drive },
            recup = recup?.takeIf { it == current.recup },
        )
        if (plan.isEmpty) {
            AppLog.i(TAG, "restore retry=skip reason=selection_changed_or_no_pending_mode")
            RestoreReport()
        } else {
            apply(plan, helper)
        }
    }

    private fun apply(plan: VehicleModeModel.RestorePlan, helper: VehiclePropertyHelper): RestoreReport {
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
        val driveStatus = when (driveWritten) {
            true -> "accepted"
            false -> "failed"
            null -> "skip"
        }
        val recupStatus = when (recupWritten) {
            true -> "accepted"
            false -> "failed"
            null -> "skip"
        }
        AppLog.i(TAG, "restore_request drive=${plan.drive ?: "none"}:$driveStatus " +
            "recup=${plan.recup ?: "none"}:$recupStatus live_state=unverified")
        return RestoreReport(
            retryDrive = plan.drive?.takeIf { driveWritten != true },
            retryRecup = plan.recup?.takeIf { recupWritten != true },
        )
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
