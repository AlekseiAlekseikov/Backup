package com.example.voiceapp3.handlers

import android.content.Context
import com.example.voiceapp3.IntentHandler
import com.example.voiceapp3.PredictionResult
import com.example.voiceapp3.car.Ex2Vehicle
import com.example.voiceapp3.car.VehiclePropertyHelper
import com.example.voiceapp3.tools.AppLog

/**
 * Рекуперация EX2: слабая, средняя, сильная.
 *
 * Запрос приложения — это intent, а не подтверждённое состояние автомобиля. Сохранённый уровень
 * обновляется только из валидного typed VHAL readback; недоступное/старое чтение не затирает факт.
 */
class RecupModeHandler(
    private val vehiclePropertyHelper: VehiclePropertyHelper,
    private val context: Context,
) : IntentHandler {

    companion object {
        private const val TAG = "RecupModeHandler"
        const val MODE_WEAK = "weak"
        const val MODE_MEDIUM = "medium"
        const val MODE_STRONG = "strong"
    }

    override fun canHandle(intent: String): Boolean = intent == "recup_mode"

    override fun handle(prediction: PredictionResult): Boolean {
        val text = (prediction.normalizedText.ifBlank { prediction.text })
            .lowercase()
            .replace('ё', 'е')
        val rawMode = (prediction.entities["mode"] as? String) ?: detectMode(text)
        val mode = VehicleModeModel.normalizeRecup(rawMode)
        if (mode == null) {
            AppLog.w(TAG, "mode_intent source=app property_id=0x2140A6F3 " +
                "result=skip reason=unrecognized_recup_mode")
            return false
        }
        val written = VehicleModePreferences.selectRecup(context, vehiclePropertyHelper, mode)
        if (!written) return false

        val readback = vehiclePropertyHelper.getVehicleIntPropertyReadback(Ex2Vehicle.RECUP_MODE, 0)
        VehicleModePreferences.syncAppModeReadback(
            context, Ex2Vehicle.RECUP_MODE, readback, trigger = "recup_mode_handler",
        )
        return true
    }

    internal fun detectMode(text: String): String? = when {
        text.contains("сильн") || text.contains("максимальн") ||
                text.contains("макс ") || text.contains("strong") -> MODE_STRONG
        text.contains("слаб") || text.contains("минимальн") ||
                text.contains("weak") -> MODE_WEAK
        text.contains("средн") || text.contains("нормальн") ||
                text.contains("medium") -> MODE_MEDIUM
        else -> null
    }
}
