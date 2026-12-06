package com.example.voiceapp3.handlers

import java.util.Locale

/** Pure normalization/mapping for the two EX2 selections that the head unit resets after parking. */
internal object VehicleModeModel {
    const val DRIVE_ECO = "eco"
    const val DRIVE_COMFORT = "comfort"
    const val DRIVE_SPORT = "sport"

    const val RECUP_WEAK = "weak"
    const val RECUP_MEDIUM = "medium"
    const val RECUP_STRONG = "strong"

    data class RestorePlan(val drive: String?, val recup: String?) {
        val isEmpty: Boolean get() = drive == null && recup == null
    }

    fun normalizeDrive(raw: String?): String? = when (canonical(raw)) {
        "eco", "эко", "еко", "экономичный", "экономичное", "экономичный режим" -> DRIVE_ECO
        "comfort", "комфорт", "обычный", "стандартный", "нормальный" -> DRIVE_COMFORT
        "sport", "спорт", "спортивный", "спортивный режим" -> DRIVE_SPORT
        else -> null
    }

    fun normalizeRecup(raw: String?): String? = when (canonical(raw)) {
        "weak", "low", "низкая", "низкий", "слабая", "слабый" -> RECUP_WEAK
        "medium", "normal", "средняя", "средний", "нормальная", "нормальный" -> RECUP_MEDIUM
        "strong", "high", "высокая", "высокий", "сильная", "сильный", "максимальная", "максимальный" -> RECUP_STRONG
        else -> null
    }

    fun driveValue(mode: String?): Int? = when (normalizeDrive(mode)) {
        DRIVE_ECO -> 570_491_137
        DRIVE_COMFORT -> 570_491_138
        DRIVE_SPORT -> 570_491_139
        else -> null
    }

    fun recupValue(mode: String?): Int? = when (normalizeRecup(mode)) {
        RECUP_WEAK -> 537_003_265
        RECUP_MEDIUM -> 537_003_266
        RECUP_STRONG -> 537_003_267
        else -> null
    }

    fun driveLabel(mode: String?): String? = when (normalizeDrive(mode)) {
        DRIVE_ECO -> "Эко"
        DRIVE_COMFORT -> "Комфорт"
        DRIVE_SPORT -> "Спорт"
        else -> null
    }

    fun recupLabel(mode: String?): String? = when (normalizeRecup(mode)) {
        RECUP_WEAK -> "Низкая"
        RECUP_MEDIUM -> "Средняя"
        RECUP_STRONG -> "Высокая"
        else -> null
    }

    fun restorePlan(drive: String?, recup: String?): RestorePlan =
        RestorePlan(normalizeDrive(drive), normalizeRecup(recup))

    private fun canonical(raw: String?): String? = raw
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.replace('ё', 'е')
        ?.takeIf { it.isNotEmpty() }
}
