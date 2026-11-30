package com.example.smarthomedashboard

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * Аудит «Энергоцентра», этап F: численные примеры отчёта аудита, неполный горизонт, цель ниже текущего заряда, шаги
 * настоящего времени (06:50 → 07:00), DST, ограничения мощности, КПД АКБ и инвертора, отпечаток обучения.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterAuditFTest {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val hour = 3_600_000L
    private val minute = 60_000L
    private val day = 86_400_000L
    private val rules = EnergyConfig.BatteryRules(reservePct = 30.0, targetPct = 100.0)
    private fun flat(watts: Double, hours: IntRange = 0..23, days: Int = 3) = EnergyForecast.Profile(hours.associateWith { watts to days })
    private val none = EnergyForecast.Profile(emptyMap())

    @Test fun auditExampleReserveAndDeficit() {
        // 39 % от 10 кВт·ч при резерве 30 % — 0,9 кВт·ч до резерва.
        assertEquals(0.9, EnergyMath.toReserveKwh(10.0, 39.0, 30.0), 1e-9)
        // Час по 1 кВт без солнца, сети и потерь — не хватит 0,1 кВт·ч.
        val r = EnergyForecast.simulate(39.0, 10.0, rules, flat(1_000.0), none, 4 * day + 23 * hour, 5 * day, utc, false)!!
        assertEquals(0.1, r.deficitKwh, 1e-9)
        assertEquals(0.9, r.hoursToReserve!!, 1e-9)
        assertEquals(true, r.reserveShort)
    }

    @Test fun unknownLoadNeverPromisesEnough() {
        // Расхода за 23:00 в профиле нет (остальные часы — 1 кВт): типично и осторожно — разные, «хватит» не говорится.
        val gap = EnergyForecast.Profile((0..22).associateWith { 100.0 to 3 })
        val r = EnergyForecast.simulate(90.0, 10.0, rules, gap, none, 4 * day + 23 * hour, 5 * day, utc, false)!!
        assertEquals(1, r.missingSteps)
        assertFalse(r.complete)
        assertNull("данных мало — не «хватит»", r.reserveShort)
        // Тот же пропуск, но заряда впритык: осторожный вариант видит нехватку — «может не хватить».
        val tight = EnergyForecast.simulate(32.0, 10.0, rules, EnergyForecast.Profile((0..22).associateWith { 100.0 to 3 } + mapOf(12 to (2_000.0 to 3))),
            none, 4 * day + 23 * hour, 5 * day, utc, false)!!
        assertEquals(true, tight.reserveShort)
        assertNull("типичный вариант нехватки не видит", tight.hoursToReserve)
        assertNotNull(tight.cautiousHoursToReserve)
    }

    @Test fun targetBelowCurrentSocDoesNotCutEnergy() {
        // 80 % при цели 60 % и солнце = дом: за час заряд остаётся 80 %.
        val r = EnergyForecast.simulate(80.0, 10.0, rules.copy(targetPct = 60.0), flat(1_000.0), flat(1_000.0), 4 * day + 12 * hour, 4 * day + 13 * hour, utc, false)!!
        assertEquals(listOf(80.0, 80.0), r.soc)
        // Излишек при заряде выше цели не прибавляет, но и не срезает.
        val surplus = EnergyForecast.simulate(80.0, 10.0, rules.copy(targetPct = 60.0), flat(500.0), flat(3_000.0), 4 * day + 12 * hour, 4 * day + 13 * hour, utc, false)!!
        assertEquals(80.0, surplus.soc.last(), 1e-9)
    }

    @Test fun stepsFollowRealTimeAndDst() {
        // 06:50 → 07:00 — десять минут, а не час.
        val at = 4 * day + 6 * hour + 50 * minute
        val end = EnergyForecast.morning(at, utc, 7)!!
        assertEquals(10 * minute, end - at)
        val r = EnergyForecast.simulate(50.0, 10.0, rules, flat(6_000.0), none, at, end, utc, false)!!
        assertEquals(1.0 / 6, r.horizonHours, 1e-9)
        assertEquals("10 мин по 6 кВт — 1 кВт·ч = 10 п.п.", 40.0, r.soc.last(), 1e-9)
        // Ночь перевода часов назад (Берлин, 26→27.10.2024): от 22:00 до 07:00 — 10 часов.
        val berlin = TimeZone.getTimeZone("Europe/Berlin")
        val evening = 1_729_972_800_000L   // 26.10.2024 22:00 CEST
        val morning = EnergyForecast.morning(evening, berlin, 7)!!
        assertEquals(10 * hour, morning - evening)
        assertEquals(10.0, EnergyForecast.simulate(90.0, 10.0, rules, flat(100.0), none, evening, morning, berlin, false)!!.horizonHours, 1e-9)
    }

    @Test fun powerLimitsAndEfficiencies() {
        // Излишек 5 кВт, заряд ограничен 1 кВт: за час +1 кВт·ч, а не +5.
        val limited = EnergyForecast.simulate(50.0, 10.0, rules.copy(maxChargeW = 1_000.0), flat(0.0), flat(5_000.0), 4 * day + 12 * hour, 4 * day + 13 * hour, utc, false)!!
        assertEquals(60.0, limited.soc.last(), 1e-9)
        // Дом 1 кВт (переменный ток), КПД инвертора 0,9 и разряда АКБ 0,95: из АКБ уходит 1/0,9/0,95 кВт·ч.
        val eff = EnergyForecast.simulate(80.0, 10.0, rules.copy(etaInverter = 0.9, etaDischarge = 0.95), flat(1_000.0), none, 4 * day + 12 * hour, 4 * day + 13 * hour, utc, false)!!
        assertEquals(80.0 - 1.0 / 0.9 / 0.95 * 10, eff.soc.last(), 1e-9)
        // Терминальная модель по умолчанию: КПД 1 — без лишней поправки.
        val terminal = EnergyForecast.simulate(80.0, 10.0, rules, flat(1_000.0), none, 4 * day + 12 * hour, 4 * day + 13 * hour, utc, false)!!
        assertEquals(70.0, terminal.soc.last(), 1e-9)
    }

    @Test fun externalPvForecastScalesTomorrowAndAdviceIsWordsOnly() {
        val pv = EnergyForecast.Profile((8..15).associateWith { 1_000.0 to 3 })   // 8 кВт·ч в сутки
        val evening = 4 * day + 20 * hour
        val scaled = EnergyForecast.simulate(50.0, 10.0, rules, flat(0.0), pv, evening, evening + day, utc, false, pvTomorrowKwh = 4.0)!!
        val plain = EnergyForecast.simulate(50.0, 10.0, rules, flat(0.0), pv, evening, evening + day, utc, false)!!
        assertTrue(scaled.pvScaled)
        assertTrue("по прогнозу HA завтра вдвое меньше солнца", scaled.soc.last() < plain.soc.last())
        // Совет — только слова: возвращается строка, команд нет (тип результата — список строк).
        val advice: List<String> = EnergyForecast.advice(EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V05"), 0, EnergyMemory(), 0, 0).copy(demo = false),
            EnergyConfig(), scaled, null)
        assertTrue(advice.all { it.isNotBlank() })
    }

    @Test fun learningBelongsToBatteryAndSources() {
        val config = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 10.0)),
            roles = mapOf(EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc")))))
        val learned = EnergyBatteryEstimator(10.0, config.battery, config.batteryFingerprint()).apply { accept(9.2, 1); accept(9.3, 2); accept(9.1, 3) }
        val saved = learned.save()
        assertEquals(9.2, EnergyBatteryEstimator.restore(saved, 10.0, config.battery, config.batteryFingerprint()).learnedKwh!!, 1e-9)
        // Замена АКБ той же ёмкости (другой блок), другой датчик заряда, обратный знак мощности — обучение не наследуется.
        val replaced = config.copy(batteries = listOf(EnergyConfig.Battery(id = "new", capacityKwh = 10.0)))
        assertNull(EnergyBatteryEstimator.restore(saved, 10.0, config.battery, replaced.batteryFingerprint()).learnedKwh)
        val otherSensor = config.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.bms_soc"))))
        assertNull(EnergyBatteryEstimator.restore(saved, 10.0, config.battery, otherSensor.batteryFingerprint()).learnedKwh)
        val inverted = config.withRole(EnergyConfig.Role(EnergyRoles.BAT_POWER, listOf(EnergyConfig.Source("sensor.p", invert = true))))
        assertNotEquals(config.batteryFingerprint(), inverted.batteryFingerprint())
    }

    @Test fun partialPackPowerGivesNoEta() {
        val config = EnergyConfig(batteries = listOf(EnergyConfig.Battery("b1", capacityKwh = 5.0), EnergyConfig.Battery("b2", capacityKwh = 5.0)),
            roles = listOf("bat_soc", "bat_power", "bat2_soc", "bat2_power").associateWith { EnergyConfig.Role(it, listOf(EnergyConfig.Source("s.$it"))) })
        val values = mapOf("s.bat_soc" to "60", "s.bat2_soc" to "60", "s.bat_power" to "-1000", "s.bat2_power" to "unavailable")
        val inputs = object : EnergyInputs {
            override val connected = true
            override val synced = true
            override fun state(id: String) = values[id]
            override fun attributes(id: String): org.json.JSONObject? = null
            override fun stale(id: String) = false
        }
        val s = EnergyModel.compute(config, EnergyTelemetry.read(config, inputs, EnergySourceMemory(), 0), EnergyMemory(), 0, 0)
        assertEquals(EnergyQuality.PARTIAL, s.battery.power.quality)
        assertNull("по части блоков время до резерва не обещается", s.battery.estimate.etaSeconds)
    }
}
