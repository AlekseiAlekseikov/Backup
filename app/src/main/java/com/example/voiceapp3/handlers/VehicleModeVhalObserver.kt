package com.example.voiceapp3.handlers

import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import com.example.voiceapp3.car.Ex2Vehicle
import com.example.voiceapp3.car.VehiclePropertyHelper
import com.example.voiceapp3.tools.AppLog
import com.timhss.capyenergy.telemetry.vhalStatusIsAvailable

/** One validated ON_CHANGE event for a global, INT32 vehicle mode property. */
internal data class VehicleModeVhalEvent(
    val propertyId: Int,
    val rawValue: Int,
    val timestampNanos: Long,
)

/** A callback edge that cannot be used as a mode value and must not change prefs. */
internal data class VehicleModeVhalUnavailable(
    val propertyId: Int,
    val status: Int?,
    val timestampNanos: Long?,
    val areaId: Int?,
    val reason: String,
)

/**
 * Best-effort ON_CHANGE subscription for DRIVE_MODE and RECUP_MODE. A caller must keep its own
 * bounded VHAL poll running as well: some vehicle HAL implementations reject these subscriptions
 * or can miss an edge. The callback only validates/enqueues facts; persistence is done elsewhere.
 */
internal class VehicleModeVhalObserver(
    private val helper: VehiclePropertyHelper,
    private val onValue: (VehicleModeVhalEvent) -> Unit,
    private val onUnavailable: (VehicleModeVhalUnavailable) -> Unit,
) {
    private val propertyIds = intArrayOf(Ex2Vehicle.DRIVE_MODE, Ex2Vehicle.RECUP_MODE)
    private var manager: CarPropertyManager? = null
    private val registeredIds = linkedSetOf<Int>()
    @Volatile private var running = false

    private val callback = object : CarPropertyManager.CarPropertyEventCallback {
        override fun onChangeEvent(value: CarPropertyValue<*>) {
            if (!running || value.propertyId !in propertyIds) return

            val reason = when {
                !vhalStatusIsAvailable(value.status) -> "status_unavailable"
                value.areaId != 0 -> "unexpected_area"
                value.value !is Int -> "value_not_int32"
                value.timestamp <= 0L -> "invalid_timestamp"
                else -> null
            }
            if (reason != null) {
                notifyUnavailable(
                    VehicleModeVhalUnavailable(
                        propertyId = value.propertyId,
                        status = value.status,
                        timestampNanos = value.timestamp,
                        areaId = value.areaId,
                        reason = reason,
                    ),
                )
                return
            }
            runCatching {
                onValue(
                    VehicleModeVhalEvent(
                        propertyId = value.propertyId,
                        rawValue = value.value as Int,
                        timestampNanos = value.timestamp,
                    ),
                )
            }.onFailure {
                AppLog.w(TAG, "callback_dispatch property_id=${propertyIdHex(value.propertyId)} " +
                    "result=skip reason=dispatch_failed error=${it.javaClass.simpleName}")
            }
        }

        override fun onErrorEvent(propId: Int, zone: Int) {
            if (!running || propId !in propertyIds) return
            notifyUnavailable(
                VehicleModeVhalUnavailable(
                    propertyId = propId,
                    status = null,
                    timestampNanos = null,
                    areaId = zone,
                    reason = "callback_error",
                ),
            )
        }
    }

    @Synchronized
    fun start(): Set<Int> {
        if (running) return registeredIds.toSet()
        running = true
        val pm = helper.propertyManager
        manager = pm
        if (pm == null) {
            AppLog.w(TAG, "subscription result=unavailable reason=property_manager_null " +
                "fallback=polling_only")
            return emptySet()
        }

        propertyIds.forEach { propertyId ->
            val registered = runCatching {
                pm.registerCallback(callback, propertyId, CarPropertyManager.SENSOR_RATE_ONCHANGE)
            }.onFailure { error ->
                AppLog.w(TAG, "subscription property_id=${propertyIdHex(propertyId)} " +
                    "result=failed reason=${error.javaClass.simpleName}")
            }.getOrDefault(false)
            if (registered) registeredIds += propertyId
            AppLog.i(TAG, "subscription property_id=${propertyIdHex(propertyId)} " +
                "result=${if (registered) "registered" else "polling_fallback"}")
        }
        return registeredIds.toSet()
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        val pm = manager
        registeredIds.toList().forEach { propertyId ->
            runCatching { pm?.unregisterCallback(callback, propertyId) }
                .onFailure {
                    AppLog.w(TAG, "unsubscribe property_id=${propertyIdHex(propertyId)} " +
                        "result=failed reason=${it.javaClass.simpleName}")
                }
        }
        registeredIds.clear()
        manager = null
        AppLog.i(TAG, "subscription result=stopped")
    }

    private fun notifyUnavailable(event: VehicleModeVhalUnavailable) {
        runCatching { onUnavailable(event) }.onFailure {
            AppLog.w(TAG, "callback_dispatch property_id=${propertyIdHex(event.propertyId)} " +
                "result=skip reason=unavailable_dispatch_failed error=${it.javaClass.simpleName}")
        }
    }

    private fun propertyIdHex(propertyId: Int): String =
        if (propertyId < 0) "unknown" else "0x${propertyId.toString(16).uppercase()}"

    companion object {
        private const val TAG = "CENTRAL_VehicleModes"
    }
}
