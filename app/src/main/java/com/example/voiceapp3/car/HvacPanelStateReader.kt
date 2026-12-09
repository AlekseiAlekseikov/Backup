package com.example.voiceapp3.car

/**
 * Фактический снимок климата для QuickPanel. null означает, что VHAL не дал
 * достоверного readback; null намеренно не подменяется prefs, последней командой
 * или значением «выключено». Для лобового stale=true явно помечает последнее
 * подтверждённое VHAL-значение, сохранённое при временной недоступности чтения.
 */
data class HvacPanelState(
    val airflowDirection: Int? = null,
    val recirculationOn: Boolean? = null,
    val windshieldHeatOn: Boolean? = null,
    /** true, если сохранён последний подтверждённый факт VHAL из-за недоступности текущего readback. */
    val windshieldHeatIsStale: Boolean = false,
    val rearGlassHeatOn: Boolean? = null,
    val maxDefrostOn: Boolean? = null,
    val steeringWheelHeatLevel: Int? = null,
    val driverSeatHeatLevel: Int? = null,
    val passengerSeatHeatLevel: Int? = null,
) {
    fun airflowLabel(): String = when (airflowDirection) {
        null -> "нет данных"
        0 -> "не задано"
        1 -> "лицо"
        2 -> "ноги"
        3 -> "лицо + ноги"
        4 -> "стекло"
        5 -> "лицо + стекло"
        6 -> "ноги + стекло"
        7 -> "лицо + ноги + стекло"
        else -> "неизвестное значение ($airflowDirection)"
    }

    companion object {
        fun onOffLabel(value: Boolean?): String = when (value) {
            true -> "вкл."
            false -> "выкл."
            null -> "нет данных"
        }

        fun levelLabel(level: Int?): String = when (level) {
            null -> "нет данных"
            0 -> "выкл."
            1 -> "уровень 1"
            2 -> "уровень 2"
            3 -> "уровень 3"
            else -> "неизвестный уровень ($level)"
        }
    }
}

/** Узкий read-only интерфейс, чтобы тестировать выбор фактических VHAL-значений. */
interface HvacPanelPropertySource {
    fun readInt(propertyId: Int, areaId: Int): Int?
    fun readBoolean(propertyId: Int, areaId: Int): Boolean?
}

/** Идентификаторы инжектируются для unit-тестов; рабочая конфигурация — [forEx2]. */
data class HvacPanelPropertyIds(
    val fanDirection: Int,
    val vendorFanDirection: Int,
    val recirculation: Int,
    val vendorRecirculation: Int,
    val seatTemperature: Int,
    val vendorSeatHeat: Int,
    val steeringWheelHeat: Int,
    /** Optional direct readback; null when a property is command-only/unverified on this vehicle. */
    val windshieldHeat: Int?,
    val glassHeatEnable: Int,
    val glassHeatScene: Int,
    val rearGlassHeat: Int,
    val maxDefrost: Int,
) {
    companion object {
        fun forEx2() = HvacPanelPropertyIds(
            fanDirection = Ex2Vehicle.HVAC_FAN_DIRECTION,
            vendorFanDirection = Ex2Vehicle.HVAC_FAN_DIR_VENDOR,
            recirculation = Ex2Vehicle.HVAC_RECIRC_ON,
            vendorRecirculation = Ex2Vehicle.HVAC_RECIRC_ON_VENDOR,
            seatTemperature = Ex2Vehicle.HVAC_SEAT_TEMPERATURE,
            vendorSeatHeat = Ex2Vehicle.HVAC_SEAT_HEAT_VENDOR,
            steeringWheelHeat = Ex2Vehicle.STEERING_WHEEL_HEAT,
            // 270535680 is a Sapo SET alias absent from the captured VHAL dump.
            // Its GET contract is unverified, so it is not a UI readback source.
            windshieldHeat = null,
            glassHeatEnable = Ex2Vehicle.GLASS_HEAT_ENABLE,
            glassHeatScene = Ex2Vehicle.GLASS_HEAT_SCENE,
            rearGlassHeat = Ex2Vehicle.REAR_DEFROST,
            maxDefrost = Ex2Vehicle.HVAC_MAX_DEFROST_ON,
        )
    }
}

/**
 * Собирает фактический снимок из readback-свойств; неизвестное состояние не заменяется
 * prefs, намерением команды или default. Для обогрева не используется 557884758 (его значение 2 не означает «вкл.»),
 * HVAC_DEFROSTER (он также меняется режимом максимального обдува) или
 * WINDSHIELD_HEAT (270535680) в EX2: Sapo SET-id отсутствует в захваченном
 * VHAL-дампе, а его GET-контракт не подтверждён. Если фактический readback лобового
 * временно недоступен/противоречив, сохраняется только последнее подтверждённое VHAL-значение
 * и явно помечается stale; новое подтверждённое значение (включая false) сразу заменяет его.
 */
class HvacPanelStateReader(
    private val properties: HvacPanelPropertySource,
    private val ids: HvacPanelPropertyIds,
) {
    constructor(helper: VehiclePropertyHelper) : this(
        properties = object : HvacPanelPropertySource {
            override fun readInt(propertyId: Int, areaId: Int): Int? =
                helper.getIntPropertyOrNull(propertyId, areaId)

            override fun readBoolean(propertyId: Int, areaId: Int): Boolean? =
                helper.getBooleanPropertyOrNull(propertyId, areaId)
        },
        ids = HvacPanelPropertyIds.forEx2(),
    )

    private var lastConfirmedWindshieldHeat: Boolean? = null

    @Synchronized
    fun read(): HvacPanelState {
        val glassFlag = readGlobalGlassHeatFlag()
        val windshieldDirect = ids.windshieldHeat?.let { propertyId ->
            firstBoolean(
                propertyId to Ex2Vehicle.HVAC_AREA,
                propertyId to AREA_GLOBAL,
            )
        }
        val freshWindshieldHeat = when {
            windshieldDirect != null && glassFlag != null && windshieldDirect != glassFlag -> null
            windshieldDirect != null -> windshieldDirect
            else -> glassFlag
        }
        if (freshWindshieldHeat != null) lastConfirmedWindshieldHeat = freshWindshieldHeat
        val windshieldHeatIsStale = freshWindshieldHeat == null && lastConfirmedWindshieldHeat != null
        val windshieldHeat = freshWindshieldHeat ?: lastConfirmedWindshieldHeat

        return HvacPanelState(
            airflowDirection = firstInt(
                { it in FAN_DIRECTION_MIN..FAN_DIRECTION_MAX },
                ids.fanDirection to Ex2Vehicle.HVAC_AREA,
                ids.fanDirection to Ex2Vehicle.TEMP_ROW1_LEFT,
                ids.fanDirection to Ex2Vehicle.TEMP_ROW1_RIGHT,
                ids.vendorFanDirection to AREA_GLOBAL,
            ),
            recirculationOn = firstBoolean(
                ids.recirculation to Ex2Vehicle.HVAC_AREA,
                ids.recirculation to Ex2Vehicle.TEMP_ROW1_LEFT,
                ids.vendorRecirculation to AREA_GLOBAL,
            ),
            windshieldHeatOn = windshieldHeat,
            windshieldHeatIsStale = windshieldHeatIsStale,
            // REAR_DEFROST — отдельное окно/зона 2. AOSP ELECTRIC_DEFROSTER
            // на этом ГУ читался постоянно false, поэтому не используем его как fallback.
            rearGlassHeatOn = firstBoolean(ids.rearGlassHeat to Ex2Vehicle.WINDSHIELD_REAR),
            maxDefrostOn = firstBoolean(
                ids.maxDefrost to Ex2Vehicle.HVAC_AREA,
                ids.maxDefrost to Ex2Vehicle.WINDSHIELD_FRONT,
            ),
            steeringWheelHeatLevel = firstInt(
                { it in SEAT_LEVEL_MIN..SEAT_LEVEL_MAX },
                ids.steeringWheelHeat to AREA_GLOBAL,
            ),
            driverSeatHeatLevel = readSeatLevel(Ex2Vehicle.SEAT_DRIVER),
            passengerSeatHeatLevel = readSeatLevel(Ex2Vehicle.SEAT_PASSENGER),
        )
    }

    private fun readSeatLevel(area: Int): Int? = firstInt(
        { it in SEAT_LEVEL_MIN..SEAT_LEVEL_MAX },
        ids.seatTemperature to area,
        ids.vendorSeatHeat to area,
    )

    /** Вендорный флаг 1/0 и сцена ГУ 1/4 — независимые readback-источники. */
    private fun readGlobalGlassHeatFlag(): Boolean? {
        val enabled = properties.readInt(ids.glassHeatEnable, AREA_GLOBAL).toBooleanFlag(1, 0)
        val scene = properties.readInt(ids.glassHeatScene, AREA_GLOBAL).toBooleanFlag(1, 4)
        return when {
            enabled != null && scene != null && enabled != scene -> null
            enabled != null -> enabled
            else -> scene
        }
    }

    private fun Int?.toBooleanFlag(on: Int, off: Int): Boolean? = when (this) {
        on -> true
        off -> false
        else -> null
    }

    private fun firstInt(valid: (Int) -> Boolean, vararg candidates: Pair<Int, Int>): Int? {
        for ((propertyId, areaId) in candidates) {
            val value = properties.readInt(propertyId, areaId) ?: continue
            if (valid(value)) return value
        }
        return null
    }

    private fun firstBoolean(vararg candidates: Pair<Int, Int>): Boolean? {
        for ((propertyId, areaId) in candidates) {
            val value = properties.readBoolean(propertyId, areaId) ?: continue
            return value
        }
        return null
    }

    private companion object {
        const val AREA_GLOBAL = 0
        const val FAN_DIRECTION_MIN = 0
        const val FAN_DIRECTION_MAX = 7
        const val SEAT_LEVEL_MIN = 0
        const val SEAT_LEVEL_MAX = 3
    }
}
