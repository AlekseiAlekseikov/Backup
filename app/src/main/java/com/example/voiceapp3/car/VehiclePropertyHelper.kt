package com.example.voiceapp3.car

import android.car.Car
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.timhss.capyenergy.telemetry.vhalStatusIsAvailable
import java.util.concurrent.ConcurrentHashMap
import kotlin.jvm.javaObjectType

/**
 * Доступ к VHAL на EX2 / IHU629G, Android 9 (API 28).
 *
 * На этом ГУ работает Car.createCar(context) без ServiceConnection —
 * дамп 1737 свойств был снят именно так.
 *
 * isPropertyAvailable на вендорных id часто false, хотя чтение/запись
 * проходят. Проверку больше не используем как запрет.
 */
class VehiclePropertyHelper(context: Context) {
    private val TAG: String = "VehiclePropertyHelper"
    private val loggedNullableReadFailures = ConcurrentHashMap.newKeySet<String>()
    private var car: Car? = null
    var propertyManager: CarPropertyManager? = null

    init {
        try {
            val created = Car.createCar(context)
            car = created
            propertyManager = created.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
            Log.i(TAG, "car_service готов, pm=$propertyManager")
        } catch (t: Throwable) {
            Log.e(TAG, "Не удалось подключить Car", t)
            car = null
            propertyManager = null
        }
    }

    fun getIntProperty(propertyId: Int, areaId: Int): Int {
        return try {
            val pm = propertyManager
            if (pm == null) {
                Log.e(TAG, "pm=null getInt $propertyId")
                -1
            } else {
                pm.getIntProperty(propertyId, areaId)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "getInt $propertyId area=$areaId", t)
            -1
        }
    }

    fun getBoolProperty(propertyId: Int, areaId: Int): Boolean {
        return try {
            val pm = propertyManager
            if (pm == null) {
                Log.e(TAG, "pm=null getBool $propertyId")
                false
            } else {
                pm.getBooleanProperty(propertyId, areaId)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "getBool $propertyId area=$areaId", t)
            false
        }
    }

    /**
     * Readback для UI, где false/0 — реальные значения, а ошибка/нет VHAL — null.
     * Старые getBoolProperty/getIntProperty остаются с их прежним контрактом.
     */
    fun getIntPropertyOrNull(propertyId: Int, areaId: Int): Int? {
        val key = "int:$propertyId:$areaId"
        val pm = propertyManager
        if (pm == null) {
            logNullableReadFailure(key, "getInt $propertyId area=$areaId", null)
            return null
        }
        return try {
            pm.getIntProperty(propertyId, areaId).also { loggedNullableReadFailures.remove(key) }
        } catch (t: Throwable) {
            logNullableReadFailure(key, "getInt $propertyId area=$areaId", t)
            null
        }
    }

    /** Read a typed INT32 property together with its VHAL sample/status and app read timestamps. */
    fun getVehicleIntPropertyReadback(propertyId: Int, areaId: Int): VehicleIntReadback {
        val pm = propertyManager
        if (pm == null) {
            return VehicleIntReadback(
                rawValue = null,
                sampleTimestampNanos = null,
                readTimestampNanos = SystemClock.elapsedRealtimeNanos(),
                status = null,
                areaId = null,
                errorCode = "manager_unavailable",
            )
        }
        return try {
            val value = pm.getProperty(Int::class.javaObjectType, propertyId, areaId)
            val readNanos = SystemClock.elapsedRealtimeNanos()
            when {
                value == null -> VehicleIntReadback(
                    rawValue = null,
                    sampleTimestampNanos = null,
                    readTimestampNanos = readNanos,
                    status = null,
                    areaId = null,
                    errorCode = "no_value",
                )
                else -> {
                    val raw = value.value as? Int
                    val errorCode = when {
                        !vhalStatusIsAvailable(value.status) -> "vhal_status_${value.status}"
                        raw == null -> "value_not_int32"
                        else -> null
                    }
                    VehicleIntReadback(
                        rawValue = raw,
                        sampleTimestampNanos = value.timestamp,
                        readTimestampNanos = readNanos,
                        status = value.status,
                        areaId = value.areaId,
                        errorCode = errorCode,
                        valueType = value.value?.javaClass?.simpleName ?: "null",
                    )
                }
            }
        } catch (error: Throwable) {
            val readNanos = SystemClock.elapsedRealtimeNanos()
            VehicleIntReadback(
                rawValue = null,
                sampleTimestampNanos = null,
                readTimestampNanos = readNanos,
                status = null,
                areaId = null,
                errorCode = "get_failed_${error.javaClass.simpleName}",
            )
        }
    }

    /** Existing HVAC-facing adapter; preserve its public shape while sharing the typed read path. */
    fun getIntPropertyReadback(propertyId: Int, areaId: Int): HvacIntReadback {
        val readback = getVehicleIntPropertyReadback(propertyId, areaId)
        return HvacIntReadback(
            rawValue = readback.rawValue,
            sampleTimestampNanos = readback.sampleTimestampNanos,
            readTimestampNanos = readback.readTimestampNanos,
            status = readback.status,
            areaId = readback.areaId,
            valueType = readback.valueType,
            errorCode = readback.errorCode,
        )
    }

    /** Diagnostic-only typed GET; QuickPanel does not use this candidate to render windshield status. */
    fun getBooleanPropertyReadback(propertyId: Int, areaId: Int): HvacBooleanReadback {
        val pm = propertyManager
        if (pm == null) {
            return HvacBooleanReadback(
                rawValue = null,
                readTimestampNanos = SystemClock.elapsedRealtimeNanos(),
                errorCode = "manager_unavailable",
            )
        }
        return try {
            val value = pm.getProperty(Boolean::class.javaObjectType, propertyId, areaId)
            val readNanos = SystemClock.elapsedRealtimeNanos()
            when {
                value == null -> HvacBooleanReadback(
                    rawValue = null,
                    readTimestampNanos = readNanos,
                    errorCode = "no_value",
                )
                else -> {
                    val raw = value.value as? Boolean
                    val errorCode = when {
                        !vhalStatusIsAvailable(value.status) -> "vhal_status_${value.status}"
                        raw == null -> "value_not_boolean"
                        else -> null
                    }
                    HvacBooleanReadback(
                        rawValue = raw,
                        sampleTimestampNanos = value.timestamp,
                        readTimestampNanos = readNanos,
                        status = value.status,
                        areaId = value.areaId,
                        valueType = value.value?.javaClass?.simpleName ?: "null",
                        errorCode = errorCode,
                    )
                }
            }
        } catch (error: Throwable) {
            HvacBooleanReadback(
                rawValue = null,
                readTimestampNanos = SystemClock.elapsedRealtimeNanos(),
                errorCode = "get_failed_${error.javaClass.simpleName}",
            )
        }
    }

    fun getBooleanPropertyOrNull(propertyId: Int, areaId: Int): Boolean? {
        val key = "bool:$propertyId:$areaId"
        val pm = propertyManager
        if (pm == null) {
            logNullableReadFailure(key, "getBool $propertyId area=$areaId", null)
            return null
        }
        return try {
            pm.getBooleanProperty(propertyId, areaId).also { loggedNullableReadFailures.remove(key) }
        } catch (t: Throwable) {
            logNullableReadFailure(key, "getBool $propertyId area=$areaId", t)
            null
        }
    }

    /** Nullable FLOAT read for signals where zero is valid and a failed read is not zero. */
    fun getFloatPropertyOrNull(propertyId: Int, areaId: Int): Float? {
        val key = "float:$propertyId:$areaId"
        val pm = propertyManager
        if (pm == null) {
            logNullableReadFailure(key, "getFloat $propertyId area=$areaId", null)
            return null
        }
        return try {
            pm.getFloatProperty(propertyId, areaId).also { loggedNullableReadFailures.remove(key) }
        } catch (t: Throwable) {
            logNullableReadFailure(key, "getFloat $propertyId area=$areaId", t)
            null
        }
    }

    private fun logNullableReadFailure(key: String, operation: String, error: Throwable?) {
        if (!loggedNullableReadFailures.add(key)) return
        val message = "$operation unavailable for readback"
        if (error == null) Log.w(TAG, "$message (pm=null)")
        else Log.w(TAG, "$message: ${error.message}", error)
    }

    fun getFloatProperty(propertyId: Int, areaId: Int): Float {
        return try {
            val pm = propertyManager
            if (pm == null) {
                Log.e(TAG, "pm=null getFloat $propertyId")
                -1f
            } else {
                pm.getFloatProperty(propertyId, areaId)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "getFloat $propertyId area=$areaId", t)
            -1f
        }
    }

    fun setIntProperty(propertyId: Int, areaId: Int, value: Int): Boolean {
        Log.i(TAG, "setInt $propertyId area=$areaId = $value")
        return try {
            val pm = propertyManager
            if (pm == null) {
                Log.e(TAG, "pm=null setInt $propertyId")
                false
            } else {
                pm.setIntProperty(propertyId, areaId, value)
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "setInt $propertyId area=$areaId value=$value", t)
            false
        }
    }

    fun setBoolProperty(propertyId: Int, areaId: Int, value: Boolean): Boolean {
        Log.i(TAG, "setBool $propertyId area=$areaId = $value")
        return try {
            val pm = propertyManager
            if (pm == null) {
                Log.e(TAG, "pm=null setBool $propertyId")
                false
            } else {
                pm.setBooleanProperty(propertyId, areaId, value)
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "setBool $propertyId area=$areaId value=$value", t)
            false
        }
    }

    fun setFloatProperty(propertyId: Int, areaId: Int, value: Float): Boolean {
        Log.i(TAG, "setFloat $propertyId area=$areaId = $value")
        return try {
            val pm = propertyManager
            if (pm == null) {
                Log.e(TAG, "pm=null setFloat $propertyId")
                false
            } else {
                pm.setFloatProperty(propertyId, areaId, value)
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "setFloat $propertyId area=$areaId value=$value", t)
            false
        }
    }

    fun disconnect() {
        try {
            car?.disconnect()
        } catch (t: Throwable) {
            Log.w(TAG, "disconnect", t)
        } finally {
            car = null
            propertyManager = null
        }
    }
}
