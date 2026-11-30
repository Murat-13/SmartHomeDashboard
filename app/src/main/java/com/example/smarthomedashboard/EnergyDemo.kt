package com.example.smarthomedashboard

import org.json.JSONObject

/**
 * Демонстрация «Энергоцентра»: выдуманные показания вместо Home Assistant. Полностью отделена от дома: ничего не читает
 * из HA и ничего туда не отправляет, в историю и журнал не пишет, оповещений не даёт. На плитке — крупная пометка «ДЕМО».
 */
internal object EnergyDemo {
    /** Один шаг сценария: показания ролей (id роли → состояние, как его прислал бы HA) и сколько секунд он длится. */
    class Step(val values: Map<String, String>, val seconds: Int = 4)

    class Scenario(
        val id: String,
        val title: String,
        val steps: List<Step>,
        val connected: Boolean = true,
        /** Отключение сети началось столько минут назад (для таймера); null — как увидит трекер. */
        val outageMinutes: Int? = null,
        /** Топология сценария: число входов, АКБ, фаз. */
        val shape: (EnergyConfig) -> EnergyConfig = { it }
    ) {
        val animated get() = steps.size > 1
    }

    private const val PREFIX = "demo."

    private val BASE = mapOf(
        "grid_voltage" to "230", "grid_power" to "0", "grid_frequency" to "50.0",
        "pv_power" to "2840", "pv1_power" to "1440", "pv1_voltage" to "200", "pv2_power" to "1400", "pv2_voltage" to "199",
        "house_power" to "1620", "house_voltage" to "230", "house_frequency" to "50.0", "house_light" to "on",
        "bat_power" to "1100", "bat_voltage" to "52.8", "bat_soc" to "78", "bat_temperature" to "24",
        "bat_cell_min" to "3.296", "bat_cell_max" to "3.314",
        "inv_mode" to "Solar", "inv_online" to "on", "inv_fault" to "0", "inv_warning" to "0", "inv_temperature" to "41",
        "weather" to "sunny", "sun" to "above_horizon"
    )

    private fun one(id: String, title: String, vararg change: Pair<String, String>, connected: Boolean = true, outage: Int? = null,
                    shape: (EnergyConfig) -> EnergyConfig = { it }) =
        Scenario(id, title, listOf(Step(BASE + change)), connected, outage, shape)

    /** То же, поверх общего набора [extra] (ночь, нет сети). */
    private fun one(id: String, title: String, extra: Map<String, String>, vararg change: Pair<String, String>, outage: Int? = null) =
        Scenario(id, title, listOf(Step(BASE + extra + change)), true, outage)

    private fun play(id: String, title: String, vararg steps: Map<String, String>, seconds: Int = 4) = play(id, title, steps.toList(), seconds)

    private fun play(id: String, title: String, steps: List<Map<String, String>>, seconds: Int = 4) =
        Scenario(id, title, steps.map { Step(BASE + it, seconds) })

    private val NIGHT = mapOf("weather" to "clear-night", "sun" to "below_horizon", "pv_power" to "0", "pv1_power" to "0", "pv2_power" to "0",
        "pv1_voltage" to "0", "pv2_voltage" to "0")
    private val NO_GRID = mapOf("grid_voltage" to "0", "grid_power" to "0", "grid_frequency" to "0")

    val scenarios: List<Scenario> = listOf(
        one("V01", "Как на эскизе: солнце, батарея заряжается"),
        one("V02", "Солнце кормит дом, батарея полная", "pv_power" to "1040", "pv1_power" to "540", "pv2_power" to "500", "house_power" to "1000",
            "bat_power" to "0", "bat_soc" to "100"),
        one("V03", "Солнце и сеть вместе", "weather" to "cloudy", "grid_power" to "1200", "grid_voltage" to "229", "pv_power" to "1800",
            "pv1_power" to "900", "pv2_power" to "900", "house_power" to "2100", "bat_power" to "800", "bat_soc" to "52"),
        one("V04", "Ночь: сеть кормит дом и заряжает батарею", NIGHT, "grid_power" to "2100", "house_power" to "1000", "bat_power" to "1000",
            "bat_soc" to "42", "inv_mode" to "Line"),
        one("V05", "Сети нет: работаем от батареи", NIGHT + NO_GRID, "house_power" to "1400", "bat_power" to "-1500", "bat_voltage" to "51.4",
            "inv_mode" to "Battery", outage = 47),
        one("V06", "Сети нет: солнце и батарея", NO_GRID, "weather" to "cloudy", "pv_power" to "700", "pv1_power" to "380", "pv2_power" to "320",
            "house_power" to "1600", "bat_power" to "-1000", "bat_soc" to "48", "inv_mode" to "Battery", outage = 125),
        Scenario("V07", "Сеть вернулась", listOf(
            Step(BASE + NIGHT + NO_GRID + mapOf("house_power" to "900", "bat_power" to "-950", "inv_mode" to "Battery"), 5),
            Step(BASE + NIGHT + mapOf("grid_power" to "0", "house_power" to "900", "bat_power" to "-950", "inv_mode" to "Battery"), 8),
            Step(BASE + NIGHT + mapOf("grid_power" to "1900", "house_power" to "900", "bat_power" to "950", "inv_mode" to "Line"), 6)), outageMinutes = 12),
        one("V08", "Дом ничего не тратит", NIGHT, "house_power" to "0", "bat_power" to "-25", "bat_soc" to "70", "inv_mode" to "Standby"),
        one("V09", "Дом обесточен", NIGHT + NO_GRID, "house_power" to "0", "house_voltage" to "0", "house_frequency" to "0", "bat_power" to "0",
            "bat_soc" to "4", "inv_mode" to "Fault", "inv_fault" to "Низкое напряжение АКБ", outage = 380),
        one("V10", "Ручной байпас: инвертор выключен", NIGHT, "bypass_external" to "on", "grid_power" to "1300", "house_power" to "1300",
            "bat_power" to "0", "inv_online" to "off", "inv_mode" to "unavailable"),
        one("V11", "Байпас внутри инвертора", NIGHT, "grid_power" to "1500", "house_power" to "1450", "bat_power" to "0", "bat_soc" to "100",
            "inv_mode" to "Bypass"),
        one("V12", "Отдаём излишки в сеть", "pv_power" to "5200", "pv1_power" to "2700", "pv2_power" to "2500", "grid_power" to "-2900",
            "house_power" to "2100", "bat_power" to "0", "bat_soc" to "100"),
        play("V13", "Заряд → ожидание → разряд и обратно",
            mapOf("bat_power" to "1800", "pv_power" to "3500", "pv1_power" to "1800", "pv2_power" to "1700"),
            mapOf("bat_power" to "0", "pv_power" to "1650", "pv1_power" to "850", "pv2_power" to "800"),
            mapOf("bat_power" to "-1300", "pv_power" to "350", "pv1_power" to "200", "pv2_power" to "150", "weather" to "cloudy"),
            mapOf("bat_power" to "0", "pv_power" to "1650", "pv1_power" to "850", "pv2_power" to "800")),
        play("V14", "Мощность: 100 Вт, 1, 3, 10 и 12 кВт",
            listOf("100", "1000", "3000", "10000", "12000").map { w ->
                mapOf("pv_power" to "0", "pv1_power" to "0", "pv2_power" to "0", "weather" to "cloudy", "grid_power" to w, "house_power" to w, "bat_power" to "0")
            }),
        play("V15", "Батарея садится: 35 → 30 → 12 → 0 %",
            listOf("35", "30", "12", "0").map { soc ->
                NIGHT + NO_GRID + mapOf("house_power" to "900", "bat_power" to if (soc == "0") "0" else "-950", "bat_soc" to soc, "inv_mode" to "Battery")
            }),
        one("V16", "Заряд неизвестен", "bat_soc" to "unknown"),
        play("V17", "Плохое напряжение сети: 180 В, 255 В, 47 Гц",
            mapOf("grid_voltage" to "182", "grid_power" to "900"), mapOf("grid_voltage" to "254", "grid_power" to "900"),
            mapOf("grid_voltage" to "228", "grid_frequency" to "47.2", "grid_power" to "900")),
        one("V18", "Нет связи с Home Assistant", connected = false),
        one("V19", "Инвертор не отвечает, батарея и счётчик работают", "inv_online" to "off", "inv_mode" to "unavailable", "pv_power" to "unavailable",
            "pv1_power" to "unavailable", "pv2_power" to "unavailable", "pv1_voltage" to "unavailable", "pv2_voltage" to "unavailable",
            "house_power" to "unavailable", "house_frequency" to "unavailable", "grid_power" to "640", "bat_power" to "-420"),
        one("V20", "Датчик сети отказал", "grid_voltage" to "unavailable", "grid_power" to "unavailable", "grid_frequency" to "unavailable"),
        Scenario("V22", "Погода: день, облака, дождь, снег, гроза, сумерки, ночь", listOf(
            "sunny" to "above_horizon", "partlycloudy" to "above_horizon", "cloudy" to "above_horizon", "rainy" to "above_horizon",
            "snowy" to "above_horizon", "lightning-rainy" to "above_horizon", "sunny" to "dusk", "clear-night" to "below_horizon",
            "sunny" to "dawn").map { (weather, sun) -> Step(BASE + mapOf("weather" to weather, "sun" to sun), 4) }),
        play("V23", "Свет в окне: горит, не горит, неизвестно", mapOf("house_light" to "on"), mapOf("house_light" to "off"), mapOf("house_light" to "unavailable")),
        one("V24", "Шесть входов солнца, два молчат", "pv_power" to "", "pv3_power" to "900", "pv3_voltage" to "310", "pv4_power" to "850",
            "pv4_voltage" to "305", "pv5_power" to "unavailable", "pv6_power" to "unavailable", shape = { it.copy(mpptCount = 6) }),
        one("V25", "Две батареи разной ёмкости", "bat_soc" to "50", "bat_power" to "600", "bat2_soc" to "80", "bat2_power" to "500",
            "bat2_voltage" to "53.1", shape = {
                it.copy(batteries = listOf(EnergyConfig.Battery("b1", "АКБ 1", "LiFePO₄", 10.0), EnergyConfig.Battery("b2", "АКБ 2", "LiFePO₄", 20.0)))
            }),
        one("V26", "Три фазы, одна пропала", "grid_voltage" to "231", "grid_voltage_l2" to "0", "grid_voltage_l3" to "229", "grid_power" to "",
            "grid_power_p1" to "700", "grid_power_p2" to "0", "grid_power_p3" to "650", shape = { it.copy(gridPhases = 3) }),
        one("V27", "Авария инвертора", "inv_mode" to "Fault", "inv_fault" to "Перегрев", "inv_temperature" to "86", "pv_power" to "0",
            "pv1_power" to "0", "pv2_power" to "0", "bat_power" to "0", "grid_power" to "1620")
    )

    fun scenario(id: String?): Scenario = scenarios.firstOrNull { it.id == id } ?: scenarios.first()

    /** Настройки для показа сценария: топология сценария, все роли читают выдуманные источники, ёмкость по умолчанию 15 кВт·ч. */
    fun config(base: EnergyConfig, scenario: Scenario): EnergyConfig {
        val shaped = scenario.shape(base)
        val withCapacity = if (shaped.capacityKwh > 0) shaped else shaped.copy(batteries = shaped.batteries.mapIndexed { i, b -> if (i == 0) b.copy(capacityKwh = 15.0) else b })
        val named = if (withCapacity.inverterModel.isBlank() && withCapacity.ratedPowerW <= 0) withCapacity.copy(inverterModel = "11 кВт", ratedPowerW = 11_000.0) else withCapacity
        // Настроены только те роли, для которых в сценарии есть показания: остальных датчиков «нет», а не «недоступно».
        val present = scenario.steps.flatMapTo(HashSet()) { step -> step.values.filterValues { it.isNotEmpty() }.keys }
        return named.copy(roles = named.catalog().filter { it.id in present }.associate { def -> def.id to EnergyConfig.Role(def.id, listOf(EnergyConfig.Source(PREFIX + def.id))) })
    }

    /** Показания шага сценария. Пустая строка — роль в этом сценарии не настроена. */
    fun inputs(scenario: Scenario, step: Int): EnergyInputs {
        val values = scenario.steps[step.coerceIn(0, scenario.steps.lastIndex)].values
        return object : EnergyInputs {
            override val connected get() = scenario.connected
            override val synced get() = scenario.connected
            override fun state(id: String) = values[id.removePrefix(PREFIX)]?.takeIf { it.isNotEmpty() }
            override fun attributes(id: String): JSONObject? = null
            override fun stale(id: String) = false
        }
    }

    /** Состояние плитки для шага сценария. [memory] — своя у каждого показа, с памятью дома не смешивается. */
    fun state(base: EnergyConfig, scenario: Scenario, step: Int, memory: EnergyMemory, now: Long, wallNow: Long): EnergyState {
        val raw = config(base, scenario)
        val values = scenario.steps[step.coerceIn(0, scenario.steps.lastIndex)].values
        // Роли с пустым значением в сценарии считаются ненастроенными (например, общая мощность при сумме входов).
        val config = raw.copy(roles = raw.roles.filterKeys { values[it] != "" })
        if (scenario.outageMinutes != null && memory.gridTracker.status == null) {
            memory.gridTracker.update(EnergyState.GridStatus.PRESENT, now, wallNow, 0)
            memory.gridTracker.update(EnergyState.GridStatus.ABSENT, now, wallNow - scenario.outageMinutes * 60_000L, 0)
        }
        val tele = EnergyTelemetry.read(config, inputs(scenario, step), memory.sources, now)
        return EnergyModel.compute(config.copy(grid = config.grid.copy(returnConfirmSec = 2)), tele, memory, now, wallNow, demo = true)
    }

    /** Какой шаг идёт на [seconds]-й секунде показа (сценарий повторяется по кругу). */
    fun stepAt(scenario: Scenario, seconds: Long): Int {
        if (!scenario.animated) return 0
        val total = scenario.steps.sumOf { it.seconds }
        var t = Math.floorMod(seconds, total.toLong()).toInt()
        scenario.steps.forEachIndexed { index, step ->
            if (t < step.seconds) return index
            t -= step.seconds
        }
        return 0
    }
}
