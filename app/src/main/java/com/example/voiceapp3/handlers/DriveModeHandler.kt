package com.example.voiceapp3.handlers

import android.content.Context
import com.example.voiceapp3.IntentHandler
import com.example.voiceapp3.PredictionResult
import com.example.voiceapp3.car.Ex2Vehicle
import com.example.voiceapp3.car.VehiclePropertyHelper
import com.example.voiceapp3.tools.AppLog

/**
 * Режимы вождения EX2: эко, комфорт, спорт.
 *
 * Запрос приложения — это intent, а не подтверждённое состояние автомобиля. Сохранённый режим
 * обновляется только из валидного typed VHAL readback; недоступное/старое чтение не затирает факт.
 */
class DriveModeHandler(
    private val vehiclePropertyHelper: VehiclePropertyHelper,
    private val context: Context,
) : IntentHandler {

    companion object {
        private const val TAG = "DriveModeHandler"
        const val MODE_ECO = "eco"
        const val MODE_COMFORT = "comfort"
        const val MODE_SPORT = "sport"
    }

    override fun canHandle(intent: String): Boolean = intent == "drive_mode"

    override fun handle(prediction: PredictionResult): Boolean {
        val text = (prediction.normalizedText.ifBlank { prediction.text })
            .lowercase()
            .replace('ё', 'е')
        val rawMode = (prediction.entities["mode"] as? String) ?: detectMode(text)
        val mode = VehicleModeModel.normalizeDrive(rawMode)
        if (mode == null) {
            AppLog.w(TAG, "mode_intent source=app property_id=0x214020D5 " +
                "result=skip reason=unrecognized_drive_mode")
            return false
        }
        val written = VehicleModePreferences.selectDrive(context, vehiclePropertyHelper, mode)
        if (!written) return false

        val readback = vehiclePropertyHelper.getVehicleIntPropertyReadback(Ex2Vehicle.DRIVE_MODE, 0)
        VehicleModePreferences.syncAppModeReadback(
            context, Ex2Vehicle.DRIVE_MODE, readback, trigger = "drive_mode_handler",
        )
        return true
    }

    internal fun detectMode(text: String): String? = when {
        text.contains("спорт") || text.contains("sport") -> MODE_SPORT
        text.contains("эко") || text.contains("эхо") ||
                text.contains("еко") || text.contains("ико") ||
                text.contains("эконом") || text.contains("экономич") ||
                text.contains("eco") -> MODE_ECO
        text.contains("комфорт") || text.contains("comfort") ||
                text.contains("обычн") || text.contains("стандарт") ||
                text.contains("нормальн") -> MODE_COMFORT
        else -> null
    }
}
