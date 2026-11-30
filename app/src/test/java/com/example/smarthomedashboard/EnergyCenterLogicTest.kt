package com.example.smarthomedashboard

import com.example.smarthomedashboard.data.TileEntity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// «Энергоцентр»: настройки, чтение показаний (единицы, качество, резервные источники) и расчётная модель.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterLogicTest {
    private fun inputs(values: Map<String, String>, units: Map<String, String> = emptyMap(), connected: Boolean = true,
                       stale: Set<String> = emptySet()) = object : EnergyInputs {
        override val connected get() = connected
        override val synced get() = connected
        override fun state(id: String) = values[id]
        override fun attributes(id: String) = units[id]?.let { JSONObject().put("unit_of_measurement", it) }
        override fun stale(id: String) = id in stale
    }

    /** Настройки, где каждая роль читает сущность `s.<роль>`. */
    private fun config(base: EnergyConfig = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 15.0))), vararg skip: String) =
        base.copy(roles = base.catalog().filter { it.id !in skip }.associate { it.id to EnergyConfig.Role(it.id, listOf(EnergyConfig.Source("s.${it.id}"))) })

    private fun state(config: EnergyConfig, values: Map<String, String>, memory: EnergyMemory = EnergyMemory(), now: Long = 100_000L,
                      units: Map<String, String> = emptyMap(), connected: Boolean = true): EnergyState {
        val tele = EnergyTelemetry.read(config, inputs(values.mapKeys { "s.${it.key}" }, units.mapKeys { "s.${it.key}" }, connected), memory.sources, now)
        return EnergyModel.compute(config, tele, memory, now, 1_700_000_000_000L + now)
    }

    private val reference = mapOf("grid_voltage" to "230", "grid_power" to "0", "grid_frequency" to "50", "pv_power" to "2840",
        "pv1_power" to "1440", "pv1_voltage" to "200", "pv2_power" to "1400", "pv2_voltage" to "199", "house_power" to "1620",
        "house_voltage" to "230", "house_frequency" to "50", "bat_power" to "1100", "bat_voltage" to "52.8", "bat_soc" to "78")

    // ---- Настройки ----

    @Test fun configRoundTripKeepsEverythingAndUnknownFields() {
        val original = config(EnergyConfig(systemId = "дача", inverterModel = "11 кВт", ratedPowerW = 11_000.0, mpptCount = 3, gridPhases = 3,
            batteries = listOf(EnergyConfig.Battery("a", "АКБ 1", "LiFePO₄", 10.0, listOf("sensor.c1", "sensor.c2")), EnergyConfig.Battery("b", "АКБ 2", "LTO", 20.0)),
            battery = EnergyConfig.BatteryRules(25.0, 95.0, 0.97, 0.95, EnergyConfig.Estimation.INTEGRAL, 20.0),
            display = EnergyConfig.Display(EnergyConfig.Fps.F15, weather = false, hint = false, batteryLabel = "Батарея"),
            demo = EnergyConfig.Demo(true, "V05")))
        val json = original.toJson().put("future_field", JSONObject().put("x", 1))
        val read = EnergyConfig.fromJson(json)
        assertEquals(original.copy(raw = read.raw), read)
        assertEquals(1, read.toJson().getJSONObject("future_field").getInt("x"))
        assertTrue("sensor.c1" in read.entityIds && "s.grid_voltage_l3" in read.entityIds && "s.pv3_power" in read.entityIds)
    }

    @Test fun missingOrBrokenBlockGivesEmptyTemplateAndWritesNothing() {
        assertEquals(EnergyConfig(), EnergyConfig.from("{}"))
        assertEquals(EnergyConfig(), EnergyConfig.from("не json"))
        assertEquals(EnergyConfig(), EnergyConfig.from("""{"energy_center":"строка"}"""))
        val broken = EnergyConfig.from("""{"energy_center":{"topology":{"mppt":99,"grid_phases":2,"batteries":[]},"battery":{"reserve_pct":"NaN","target_pct":-5}}}""")
        assertEquals(EnergyConfig.MAX_MPPT, broken.mpptCount)
        assertEquals(1, broken.gridPhases)
        assertEquals(1, broken.batteries.size)
        assertEquals(30.0, broken.battery.reservePct, 0.0)
        assertTrue(broken.battery.targetPct >= broken.battery.reservePct)
    }

    @Test fun newerVersionIsReadOnlyAndNotOverwritten() {
        val stored = JSONObject().put("button_size", 700).put(EnergyConfig.KEY, JSONObject().put("version", EnergyConfig.VERSION + 1).put("something_new", true))
        val config = EnergyConfig.from(stored.toString())
        assertTrue(config.readOnly)
        assertEquals(stored.toString(), JSONObject(config.copy(systemId = "x").writeTo(stored.toString())).toString())
        val tile = TileEntity("t", EnergyConfig.TYPE, "grid", "Энергоцентр", 0, 0, 1, 1, config = stored.toString())
        assertNotNull(EnergyDraft(tile).validationError())
    }

    @Test fun newTileConfigKeepsForeignKeysAndSize() {
        val json = JSONObject(EnergyConfig.newTileConfig("""{"button_size":800,"other":"x"}"""))
        assertEquals(800, json.getInt("button_size"))
        assertEquals(EnergyConfig.DEFAULT_HEIGHT, json.getInt("widget_height"))
        assertEquals("x", json.getString("other"))
        assertTrue(json.has(EnergyConfig.KEY))
    }

    @Test fun disarmedConfigTurnsOffAutomationAfterTransfer() {
        val armed = EnergyConfig(smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "ha1"),
            rules = listOf(EnergyRuleConfig("r", "Ночной заряд", armed = true)))
        val moved = armed.disarmed()
        assertEquals(EnergyConfig.SmartMode.OBSERVE, moved.smart.mode)
        assertFalse(moved.smart.localExecutor)
        assertTrue(moved.rules.none { it.armed })
    }

    @Test fun draftRejectsSameSensorCountedTwice() {
        val tile = TileEntity("t", EnergyConfig.TYPE, "grid", "Энергоцентр", 0, 0, 1, 1, config = "{}")
        val draft = EnergyDraft(tile)
        assertNull(draft.validationError())
        draft.update { it.withRole(EnergyConfig.Role("pv1_power", listOf(EnergyConfig.Source("sensor.pv")))).withRole(EnergyConfig.Role("pv_power", listOf(EnergyConfig.Source("sensor.pv")))) }
        assertTrue(draft.validationError()!!.contains("дважды"))
        draft.update { it.withRole(EnergyConfig.Role("pv_power", listOf(EnergyConfig.Source("sensor.total")))) }
        assertNull(draft.validationError())
        draft.update { it.copy(battery = it.battery.copy(reservePct = 80.0, targetPct = 60.0)) }
        assertNotNull(draft.validationError())
    }

    // ---- Показания ----

    @Test fun unitsAreNormalizedAndWrongUnitsRejected() {
        fun parse(kind: EnergyRoles.Kind, raw: String, unit: String, invert: Boolean = false) = EnergyTelemetry.parse(kind, raw, unit, invert)
        assertEquals(2840.0, parse(EnergyRoles.Kind.POWER, "2.84", "kW").value!!, 1e-9)
        assertEquals(-1100.0, parse(EnergyRoles.Kind.POWER, "1100", "W", invert = true).value!!, 0.0)
        assertEquals(3.312, parse(EnergyRoles.Kind.VOLTAGE, "3312", "mV").value!!, 1e-9)
        assertEquals(1.5, parse(EnergyRoles.Kind.ENERGY, "1500", "Wh").value!!, 1e-9)
        assertEquals(0.25, parse(EnergyRoles.Kind.CURRENT, "250", "mA").value!!, 1e-9)
        assertEquals(25.0, parse(EnergyRoles.Kind.TEMPERATURE, "77", "°F").value!!, 1e-9)
        assertEquals(12.5, parse(EnergyRoles.Kind.POWER, "12,5", "").value!!, 0.0)
        // «ВА» — не «Вт», «А·ч» — не «кВт·ч»: неверная единица не становится числом.
        assertEquals(EnergyQuality.INVALID, parse(EnergyRoles.Kind.POWER, "500", "VA").quality)
        assertEquals(EnergyQuality.INVALID, parse(EnergyRoles.Kind.ENERGY, "280", "Ah").quality)
        // Подтверждённый ноль — исправное значение; мусор и выход за пределы — нет.
        assertEquals(EnergyQuality.VALID, parse(EnergyRoles.Kind.POWER, "0", "W").quality)
        assertEquals(0.0, parse(EnergyRoles.Kind.POWER, "-0", "W").value!!, 0.0)
        listOf("NaN", "Infinity", "1e999", "abc", "").forEach { assertEquals(it, EnergyQuality.INVALID, parse(EnergyRoles.Kind.POWER, it, "W").quality) }
        listOf("-1", "101").forEach { assertEquals(it, EnergyQuality.INVALID, parse(EnergyRoles.Kind.PERCENT, it, "%").quality) }
        assertEquals(1.0, parse(EnergyRoles.Kind.BINARY, "on", "").value!!, 0.0)
        assertEquals(0.0, parse(EnergyRoles.Kind.BINARY, "off", "").value!!, 0.0)
        assertEquals(1.0, parse(EnergyRoles.Kind.BINARY, "off", "", invert = true).value!!, 0.0)
        assertEquals(EnergyQuality.INVALID, parse(EnergyRoles.Kind.BINARY, "maybe", "").quality)
    }

    @Test fun unavailableUnknownAndMissingAreNotZero() {
        val c = config()
        listOf("unavailable", "unknown").forEach { word ->
            val s = state(c, reference + ("bat_soc" to word) + ("pv_power" to word))
            assertNull(s.battery.soc.value)
            // Общий датчик солнца недоступен — вместо прочерка сумма входов с пометкой «расчёт» (EC-AUD-020).
            assertEquals(EnergyQuality.ESTIMATED, s.pv.power.quality)
            assertTrue(s.pv.power.reason, s.pv.power.reason.startsWith("общий датчик"))
            val none = state(c, reference + ("bat_soc" to word) + ("pv_power" to word) + ("pv1_power" to word) + ("pv2_power" to word))
            assertNull(none.pv.power.value)
            assertFalse(none.flows.pv.active)
            assertNull(s.battery.estimate.remainingKwh)
        }
        val missing = state(c, reference - "house_power")
        assertEquals(EnergyQuality.UNAVAILABLE, missing.house.power.quality)
        assertNull(missing.balanceW)
    }

    @Test fun attributeSourceAndUnitOverride() {
        val c = EnergyConfig().withRole(EnergyConfig.Role("bat_soc", listOf(EnergyConfig.Source("sensor.bms", attribute = "soc"))))
            .withRole(EnergyConfig.Role("pv_power", listOf(EnergyConfig.Source("sensor.pv", unit = "kW"))))
        val src = object : EnergyInputs {
            override val connected = true
            override val synced = true
            override fun state(id: String) = if (id == "sensor.pv") "1.2" else "ok"
            override fun attributes(id: String) = JSONObject().put("soc", 64).put("unit_of_measurement", "W")
            override fun stale(id: String) = false
        }
        val tele = EnergyTelemetry.read(c, src, EnergySourceMemory(), 0)
        assertEquals(64.0, tele.of("bat_soc").value!!, 0.0)
        assertEquals(1200.0, tele.of("pv_power").value!!, 1e-9)
    }

    @Test fun backupSourceTakesOverAndPrimaryReturnsAfterDelay() {
        val c = EnergyConfig(grid = EnergyConfig.GridRules(primaryRecoverSec = 30))
            .withRole(EnergyConfig.Role("grid_voltage", listOf(EnergyConfig.Source("sensor.main"), EnergyConfig.Source("sensor.spare"))))
        val memory = EnergySourceMemory()
        fun read(main: String, spare: String, now: Long) =
            EnergyTelemetry.read(c, inputs(mapOf("sensor.main" to main, "sensor.spare" to spare)), memory, now).of("grid_voltage")
        assertEquals(0, read("230", "229", 0).source)
        val onBackup = read("unavailable", "229", 1_000)
        assertEquals(1, onBackup.source)
        assertEquals(229.0, onBackup.live!!, 0.0)
        assertTrue(onBackup.backup)
        // Основной ожил: ещё 30 с работаем с резервного, потом возвращаемся.
        assertEquals(1, read("231", "229", 2_000).source)
        assertEquals(1, read("231", "229", 31_000).source)
        assertEquals(0, read("231", "229", 32_500).source)
        // Оба исправны, но расходятся — расхождение видно.
        assertTrue(read("231", "180", 40_000).conflict)
        assertFalse(read("231", "229", 41_000).conflict)
        // Никто не отвечает — «недоступно», а не ноль.
        val none = read("unavailable", "unknown", 50_000)
        assertNull(none.value)
        assertEquals(EnergyQuality.UNAVAILABLE, none.quality)
    }

    @Test fun lostConnectionKeepsLastKnownGreyAndStopsFlows() {
        val c = config()
        val s = state(c, reference, connected = false)
        assertEquals(EnergyState.Link.OFFLINE, s.link)
        assertEquals(EnergyQuality.STALE, s.pv.power.quality)
        assertEquals(2840.0, s.pv.power.value!!, 0.0)
        assertNull(s.pv.power.number)
        assertFalse(s.flows.pv.active || s.flows.house.active || s.flows.battery.active || s.flows.grid.active)
        assertEquals(EnergyState.GridStatus.UNKNOWN, s.grid.status)
        assertEquals("Нет связи с Home Assistant", s.hint)
    }

    @Test fun manualValueIsMarkedAndDoesNotDriveFlows() {
        val def = EnergyRoles.Def("x", EnergyRoles.Node.HOUSE, EnergyRoles.Kind.POWER, "x", manual = true)
        val m = EnergyTelemetry.role(def, EnergyConfig.Role("x", manual = 500.0), inputs(emptyMap()), EnergySourceMemory(), 0, 0)
        assertEquals(EnergyQuality.MANUAL, m.quality)
        assertNull(m.live)
        assertNull(m.number)
    }

    // ---- Модель ----

    @Test fun referenceScenarioMatchesSketchNumbers() {
        val s = state(config(), reference)
        assertEquals(EnergyState.GridStatus.PRESENT, s.grid.status)
        assertFalse("сеть есть, но при 0 Вт точки не бегут", s.flows.grid.active)
        assertTrue(s.flows.gridWave && s.flows.houseWave)
        assertTrue(s.flows.pv.active && s.flows.pv.inward)
        assertTrue(s.flows.house.active)
        assertTrue("заряд: от инвертора к АКБ", s.flows.battery.active && !s.flows.battery.inward)
        assertEquals(EnergyState.Direction.CHARGE, s.battery.direction)
        assertEquals(11.7, s.battery.estimate.remainingKwh!!, 1e-9)
        assertEquals(7.2, s.battery.estimate.toReserveKwh!!, 1e-9)
        assertEquals(3.3, s.battery.estimate.toTargetKwh!!, 1e-9)
        assertEquals(3.0 * 3600, s.battery.estimate.etaSeconds!!, 1.0)
        assertEquals("До 100% ≈ 3 ч", s.battery.estimate.etaText)
        assertEquals(120.0, s.balanceW!!, 1e-9)
        assertEquals("Дом питается от солнца · батарея заряжается", s.hint)
    }

    @Test fun gridPresenceComesFromVoltageNotPower() {
        val c = config(skip = arrayOf("grid_present"))
        // 0 Вт при 230 В — сеть есть.
        assertEquals(EnergyState.GridStatus.PRESENT, state(c, reference).grid.status)
        // 0 В — сети нет: красный статус, волны и точек нет, дом работает от АКБ.
        val out = state(c, reference + mapOf("grid_voltage" to "0", "bat_power" to "-1500", "pv_power" to "0"))
        assertEquals(EnergyState.GridStatus.ABSENT, out.grid.status)
        assertFalse(out.flows.gridWave)
        assertFalse(out.flows.grid.active)
        assertTrue(out.flows.house.active && out.flows.houseWave)
        assertTrue(out.flows.battery.active && out.flows.battery.inward)
        assertTrue(out.hint.startsWith("Работаем от батареи"))
        // Датчик сети недоступен и резерва нет — «нет данных», а не «сети нет», даже при 0 Вт.
        val unknown = state(c, reference + mapOf("grid_voltage" to "unavailable", "grid_power" to "0"))
        assertEquals(EnergyState.GridStatus.UNKNOWN, unknown.grid.status)
        assertNull(unknown.grid.ac)
        assertFalse(unknown.flows.grid.active)
    }

    @Test fun presenceSensorWinsAndInvertedContactWorks() {
        val c = config().withRole(EnergyConfig.Role("grid_present", listOf(EnergyConfig.Source("s.grid_present", invert = true))))
        assertEquals(EnergyState.GridStatus.ABSENT, state(c, reference + ("grid_present" to "on")).grid.status)
        assertEquals(EnergyState.GridStatus.PRESENT, state(c, reference + ("grid_present" to "off") + ("grid_voltage" to "unavailable")).grid.status)
    }

    @Test fun gridQualityLevelsWithHysteresis() {
        val c = config(skip = arrayOf("grid_present"))
        val memory = EnergyMemory()
        fun at(v: String, now: Long) = state(c, reference + ("grid_voltage" to v), memory, now).grid
        assertEquals(EnergyState.Level.OK, at("230", 0).level)
        val low = at("199", 1_000)
        assertEquals(EnergyState.GridStatus.FAULTY, low.status)
        assertEquals(EnergyState.Level.WARN, low.level)
        assertTrue(low.reason.contains("Низкое напряжение"))
        // 201 В — внутри запаса гистерезиса 3 В: предупреждение держится; 204 В — снято.
        assertEquals(EnergyState.Level.WARN, at("201", 2_000).level)
        assertEquals(EnergyState.Level.OK, at("204", 3_000).level)
        assertEquals(EnergyState.Level.CRIT, at("256", 4_000).level)
        assertEquals(EnergyState.Level.CRIT, at("179", 5_000).level)
        val hz = state(c, reference + ("grid_frequency" to "47.2"), EnergyMemory()).grid
        assertEquals(EnergyState.Level.CRIT, hz.level)
        assertTrue(hz.reason.contains("Частота"))
    }

    @Test fun gridReturnIsConfirmedAndOutageTimed() {
        val c = config(EnergyConfig(grid = EnergyConfig.GridRules(returnConfirmSec = 5)), "grid_present")
        val memory = EnergyMemory()
        fun at(v: String, now: Long) = state(c, reference + ("grid_voltage" to v), memory, now).grid
        assertEquals(EnergyState.GridStatus.PRESENT, at("230", 0).status)
        val lost = at("0", 10_000)
        assertEquals(EnergyState.GridStatus.ABSENT, lost.status)
        assertNotNull(lost.outageSince)
        assertTrue(at("0", 10_000 + 12 * 60_000).outageText.contains("12 мин"))
        // Вернулась: 5 с подтверждения статус ещё красный, потом зелёный и таймер снят.
        val t = 10_000L + 20 * 60_000
        assertEquals(EnergyState.GridStatus.ABSENT, at("229", t).status)
        assertEquals(t + 5_000, memory.gridTracker.nextCheckAt)
        assertEquals(EnergyState.GridStatus.ABSENT, at("229", t + 4_000).status)
        val back = at("229", t + 5_000)
        assertEquals(EnergyState.GridStatus.PRESENT, back.status)
        assertNull(back.outageSince)
    }

    @Test fun outageSeenAtStartupHasUnknownBeginning() {
        val c = config(skip = arrayOf("grid_present"))
        val g = state(c, reference + ("grid_voltage" to "0")).grid
        assertEquals(EnergyState.GridStatus.ABSENT, g.status)
        assertNull(g.outageSince)
        assertEquals("Начало отключения неизвестно", g.outageText)
    }

    @Test fun exportReversesGridFlowAndKeepsSign() {
        val s = state(config(), reference + mapOf("grid_power" to "-2900", "pv_power" to "5200", "bat_power" to "0"))
        assertTrue(s.flows.grid.active)
        assertFalse("отдача: от инвертора в сеть", s.flows.grid.inward)
        assertEquals(-2900.0, s.grid.power.value!!, 0.0)
        assertEquals(EnergyState.GridStatus.PRESENT, s.grid.status)
    }

    @Test fun houseWithZeroConsumptionIsStillPowered() {
        val s = state(config(skip = arrayOf("house_powered")), reference + ("house_power" to "0"))
        assertEquals(true, s.house.powered)
        assertFalse(s.flows.house.active)
        assertTrue(s.flows.houseWave)
    }

    @Test fun deEnergizedHouseTurnsWindowOffWhateverTheLightSays() {
        val s = state(config(skip = arrayOf("house_powered")), reference + mapOf("house_voltage" to "0", "house_power" to "0", "house_light" to "on"))
        assertEquals(false, s.house.powered)
        assertFalse(s.flows.houseWave)
        assertEquals("Дом без электричества", s.hint)
    }

    @Test fun lightEntityStates() {
        val c = config()
        assertEquals(EnergyState.Light.ON, state(c, reference + ("house_light" to "on")).house.light)
        assertEquals(EnergyState.Light.OFF, state(c, reference + ("house_light" to "off")).house.light)
        assertEquals(EnergyState.Light.UNKNOWN, state(c, reference + ("house_light" to "unavailable")).house.light)
        assertEquals(EnergyState.Light.UNSET, state(config(skip = arrayOf("house_light")), reference).house.light)
    }

    @Test fun externalBypassRoutesAroundInverterOnlyWhenConfirmed() {
        val c = config()
        val bypass = state(c, reference + mapOf("bypass_external" to "on", "grid_power" to "1300", "house_power" to "1300", "bat_power" to "0", "pv_power" to "0"))
        assertTrue(bypass.house.bypass)
        assertTrue(bypass.flows.bypass.active)
        assertFalse("выход инвертора домом не считается", bypass.flows.house.active)
        assertFalse(bypass.flows.grid.active)
        // Внутренний режим BYPASS инвертора — не обход: путь через корпус.
        val internal = state(c, reference + mapOf("inv_mode" to "Bypass", "bypass_external" to "off", "grid_power" to "1500"))
        assertFalse(internal.house.bypass)
        assertFalse(internal.flows.bypass.active)
        assertTrue(internal.flows.grid.active && internal.flows.house.active)
        assertEquals("байпас", internal.inverter.mode)
        // Датчик байпаса недоступен — обход не рисуется.
        assertFalse(state(c, reference + ("bypass_external" to "unavailable")).house.bypass)
    }

    @Test fun pvIsSumOfChannelsAndPartialWhenSomeAreMissing() {
        val c = config(EnergyConfig(mpptCount = 3), "pv_power")
        val full = state(c, reference + mapOf("pv3_power" to "500"))
        assertEquals(3340.0, full.pv.power.value!!, 1e-9)
        assertEquals(EnergyQuality.VALID, full.pv.power.quality)
        val partial = state(c, reference + mapOf("pv3_power" to "unavailable"))
        assertEquals(2840.0, partial.pv.power.value!!, 1e-9)
        assertEquals(EnergyQuality.PARTIAL, partial.pv.power.quality)
        assertEquals(2, partial.pv.covered)
        assertEquals(3, partial.pv.total)
        // Общий датчик есть — входы к нему не прибавляются.
        assertEquals(2840.0, state(config(EnergyConfig(mpptCount = 3)), reference + mapOf("pv3_power" to "500")).pv.power.value!!, 0.0)
        // Мощность входа из U × I (постоянный ток), если своего датчика нет.
        val ui = state(config(EnergyConfig(mpptCount = 1), "pv_power", "pv1_power"), mapOf("pv1_voltage" to "200", "pv1_current" to "7.5"))
        assertEquals(1500.0, ui.pv.power.value!!, 1e-9)
    }

    @Test fun nightPvZeroIsMeasuredZeroWithoutFlow() {
        val s = state(config(), reference + mapOf("pv_power" to "0", "sun" to "below_horizon", "weather" to "clear-night"))
        assertEquals(0.0, s.pv.power.value!!, 0.0)
        assertEquals(EnergyQuality.VALID, s.pv.power.quality)
        assertFalse(s.flows.pv.active)
        assertEquals(EnergyState.Daylight.NIGHT, s.sky.daylight)
    }

    @Test fun twoBatteriesGiveCapacityWeightedSoc() {
        val two = EnergyConfig(batteries = listOf(EnergyConfig.Battery("a", "АКБ 1", capacityKwh = 10.0), EnergyConfig.Battery("b", "АКБ 2", capacityKwh = 20.0)))
        val c = config(two)
        val s = state(c, reference + mapOf("bat_soc" to "50", "bat2_soc" to "80", "bat_power" to "600", "bat2_power" to "500"))
        assertEquals(70.0, s.battery.soc.value!!, 1e-9)
        assertEquals(1100.0, s.battery.power.value!!, 1e-9)
        assertEquals(21.0, s.battery.estimate.remainingKwh!!, 1e-9)
        // Заряда одного блока нет — общий заряд неизвестен, а не «70».
        val partial = state(c, reference + mapOf("bat_soc" to "50", "bat2_soc" to "unavailable", "bat_power" to "600", "bat2_power" to "500"))
        assertNull(partial.battery.soc.value)
        assertTrue(partial.battery.soc.reason.contains("1 из 2"))
        assertNull(partial.battery.estimate.remainingKwh)
    }

    @Test fun threePhaseGridPartialLoss() {
        val c = config(EnergyConfig(gridPhases = 3), "grid_present", "grid_power")
        val ok = state(c, reference + mapOf("grid_voltage_l2" to "231", "grid_voltage_l3" to "229", "grid_power_p1" to "700", "grid_power_p2" to "300", "grid_power_p3" to "650"))
        assertEquals(EnergyState.GridStatus.PRESENT, ok.grid.status)
        assertEquals(1650.0, ok.grid.power.value!!, 1e-9)
        val lost = state(c, reference + mapOf("grid_voltage_l2" to "0", "grid_voltage_l3" to "229", "grid_power_p1" to "700", "grid_power_p2" to "0", "grid_power_p3" to "650"))
        assertEquals(EnergyState.GridStatus.FAULTY, lost.grid.status)
        assertTrue(lost.grid.reason.contains("L2"))
        assertEquals(true, lost.grid.ac)
        // Одна фаза неизвестна — не «сети нет» и не три исправные фазы.
        val unknown = state(c, reference + mapOf("grid_voltage_l2" to "unavailable", "grid_voltage_l3" to "229"))
        assertEquals(EnergyState.GridStatus.PRESENT, unknown.grid.status)
        assertTrue(unknown.grid.reason.contains("L2"))
        assertTrue(unknown.grid.voltageLabel.startsWith("2 из 3"))
        val allGone = state(c, reference + mapOf("grid_voltage" to "0", "grid_voltage_l2" to "0", "grid_voltage_l3" to "0"))
        assertEquals(EnergyState.GridStatus.ABSENT, allGone.grid.status)
    }

    @Test fun batteryPowerFromVoltageTimesCurrent() {
        val s = state(config(skip = arrayOf("bat_power")), reference + mapOf("bat_voltage" to "52.0", "bat_current" to "-20"))
        assertEquals(-1040.0, s.battery.power.value!!, 1e-9)
        assertEquals(EnergyState.Direction.DISCHARGE, s.battery.direction)
    }

    @Test fun socStatesAndEtaTexts() {
        val c = config()
        fun eta(soc: String, power: String) = state(c, reference + mapOf("bat_soc" to soc, "bat_power" to power)).battery.estimate
        assertEquals("Ожидание", eta("70", "5").etaText)
        assertEquals("Цель достигнута", eta("100", "300").etaText)
        assertEquals("Резерв достигнут", eta("30", "-900").etaText)
        assertEquals("Резерв достигнут", eta("12", "-900").etaText)
        assertEquals(0.0, eta("12", "-900").toReserveKwh!!, 0.0)
        // Разряд 1,5 кВт при КПД 0,95 из 7,2 кВт·ч до резерва — 4,56 ч.
        val eff = state(config(EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 15.0)), battery = EnergyConfig.BatteryRules(etaDischarge = 0.95))),
            reference + mapOf("bat_soc" to "78", "bat_power" to "-1500")).battery.estimate
        assertEquals(4.56 * 3600, eff.etaSeconds!!, 1.0)
        assertEquals("До резерва ≈ 4 ч 30 мин", eff.etaText)
        // Ёмкость не задана — только проценты, без выдуманных кВт·ч.
        val noCapacity = state(config(EnergyConfig()), reference).battery.estimate
        assertNull(noCapacity.remainingKwh)
        assertEquals("—", noCapacity.etaText)
    }

    @Test fun inverterFaultAndOfflineAreShown() {
        val c = config()
        val fault = state(c, reference + mapOf("inv_fault" to "Перегрев"))
        assertEquals("Перегрев", fault.inverter.fault)
        assertEquals("Авария: Перегрев", fault.hint)
        assertNull(state(c, reference + mapOf("inv_fault" to "0")).inverter.fault)
        assertEquals("нет связи", state(c, reference + mapOf("inv_online" to "off")).inverter.mode)
        assertEquals(1620.0 * 100 / 11_000, state(config(EnergyConfig(ratedPowerW = 11_000.0), "inv_load_percent"), reference).inverter.loadPct!!, 1e-9)
    }

    // ---- Формулы и подписи ----

    @Test fun mathFromSpecification() {
        assertEquals(120.0, EnergyMath.balance(2840.0, 0.0, 1100.0, 1620.0), 1e-9)
        assertEquals(11.7, EnergyMath.remainingKwh(15.0, 78.0), 1e-9)
        assertEquals(7.2, EnergyMath.toReserveKwh(15.0, 78.0, 30.0), 1e-9)
        assertEquals(3.3, EnergyMath.toTargetKwh(15.0, 78.0, 100.0), 1e-9)
        assertEquals(3.0, EnergyMath.chargeHours(3.3, 1100.0, 1.0), 1e-9)
        assertEquals(4.56, EnergyMath.dischargeHours(7.2, 1500.0, 0.95), 1e-9)
        assertEquals(70.0, EnergyMath.weightedSoc(listOf(50.0 to 10.0, 80.0 to 20.0)), 1e-9)
    }

    @Test fun textsUseRussianFormatAndDoNotClipLargePower() {
        assertEquals("2,84 кВт", EnergyText.power(2840.0))
        assertEquals("640 Вт", EnergyText.power(640.0))
        assertEquals("0 Вт", EnergyText.power(0.0, signed = true))
        assertEquals("+1,10 кВт", EnergyText.power(1100.0, signed = true))
        assertEquals("−1,50 кВт", EnergyText.power(-1500.0, signed = true))
        assertEquals("12,0 кВт", EnergyText.power(12_000.0))
        assertEquals("1,00 кВт", EnergyText.power(999.6))
        assertEquals("—", EnergyText.power(null))
        assertEquals("52,8 В", EnergyText.volts(52.8))
        assertEquals("230 В", EnergyText.volts(230.2))
        assertEquals("50,0 Гц", EnergyText.hertz(50.0))
        assertEquals("≈ 45 мин", EnergyText.about(44.0 * 60))
        assertEquals("≈ 3 ч", EnergyText.about(3.0 * 3600))
        assertEquals("≈ 2 д", EnergyText.about(50.0 * 3600))
        assertEquals("—", EnergyText.about(-5.0))
        assertEquals("—", EnergyText.about(Double.POSITIVE_INFINITY))
        assertEquals("2 ч 05 мин", EnergyText.lasting(125 * 60_000L))
    }

    @Test fun flowScaleIsMonotonicAndSaturatesAtTenKilowatts() {
        val points = listOf(100.0, 1_000.0, 3_000.0, 10_000.0).map(EnergyFlowView::load)
        assertTrue(points.zipWithNext().all { (a, b) -> b > a })
        assertEquals(1f, EnergyFlowView.load(10_000.0), 1e-6f)
        assertEquals(1f, EnergyFlowView.load(12_000.0), 0f)
        assertEquals(0f, EnergyFlowView.load(0.0), 0f)
    }

    // ---- Перенос датчиков из старых плиток ----

    @Test fun importTakesOwnerBindingsFromOtherTilesWithoutChangingThem() {
        val inverter = InverterModernConfig().let { c ->
            listOf(InverterModernConfig.ROLE_PV1_POWER to "sensor.pv1", InverterModernConfig.ROLE_BATTERY_POWER to "sensor.bat_p",
                InverterModernConfig.ROLE_GRID_VOLTAGE to "sensor.grid_v", InverterModernConfig.ROLE_LOAD_POWER to "sensor.load",
                InverterModernConfig.ROLE_PRIORITY to "select.priority")
                .fold(c) { acc, (role, id) -> acc.withRow(acc.row(role)!!.copy(entityId = id)) }.copy(invertBatterySign = true, ratedPowerW = 6_000.0)
        }
        val battery = BatteryModernConfig().let { c -> c.withRow(c.row(BatteryModernConfig.ROLE_SOC)!!.copy(entityId = "sensor.soc")) }
        val tiles = listOf(
            TileEntity("i", InverterModernConfig.TYPE, "grid", "Инвертор", 0, 0, 1, 1, config = inverter.writeTo("{}")),
            TileEntity("b", BatteryModernConfig.TYPE, "grid", "АКБ", 0, 0, 1, 1, config = battery.writeTo("{}")))
        val before = tiles.map { it.config }
        val start = EnergyConfig().withRole(EnergyConfig.Role("house_power", listOf(EnergyConfig.Source("sensor.mine"))))
        val result = EnergyImport.from(tiles, start)
        assertEquals("sensor.pv1", result.config.role("pv1_power").sources.single().entityId)
        assertTrue("обратный знак АКБ переносится", result.config.role("bat_power").sources.single().invert)
        assertEquals("sensor.soc", result.config.role("bat_soc").sources.single().entityId)
        assertEquals("уже выбранное не затирается", "sensor.mine", result.config.role("house_power").sources.single().entityId)
        assertEquals(6_000.0, result.config.ratedPowerW, 0.0)
        val control = result.config.controls.single()
        assertEquals("select.priority", control.entityId)
        assertEquals(EnergyPolicy.PIN, control.policy)
        assertEquals(before, tiles.map { it.config })
        assertEquals(0, EnergyImport.from(tiles, result.config).taken)
    }

    @Test fun newTileShrinksIntoFreePlaceInsteadOfCoveringNeighbours() {
        // Страница занята, свободно только окно 520×320 слева вверху: плитка 960×540 встаёт туда в половину размера, 16:9.
        fun tile(id: String, x: Int, y: Int, w: Int, h: Int) = TileEntity(id, "sensor", "grid", id, x, y, 1, 1, config = """{"button_size":$w,"widget_height":$h}""")
        val busy = listOf(tile("a", 560, 40, 1340, 1060), tile("b", 20, 380, 520, 720))
        val full = TilePlacement.place(busy, "grid", EnergyConfig.DEFAULT_WIDTH, EnergyConfig.DEFAULT_HEIGHT, 1920, 1200)
        assertTrue("без уменьшения плитка легла бы на соседей", full.overlap > 0)
        val spot = TilePlacement.place(busy, "grid", EnergyConfig.DEFAULT_WIDTH, EnergyConfig.DEFAULT_HEIGHT, 1920, 1200, TilePlacement.VIDEO_SCALES)
        assertEquals(0L, spot.overlap)
        assertEquals(480 to 270, spot.width to spot.height)
        assertTrue(spot.x + spot.width <= 560 && spot.y + spot.height <= 380)
    }

    @Test fun everyRoleEntityIsFoundBySubscriptionScanner() {
        val c = config(EnergyConfig(mpptCount = 3, gridPhases = 3, batteries = listOf(EnergyConfig.Battery(cells = listOf("sensor.cell_1", "sensor.cell_2")), EnergyConfig.Battery("b2", "АКБ 2"))))
            .withRole(EnergyConfig.Role("grid_voltage", listOf(EnergyConfig.Source("s.grid_voltage"), EnergyConfig.Source("sensor.backup_voltage"))))
            .copy(controls = listOf(EnergyControlConfig("p", EnergyControlConfig.Kind.PRIORITY, "Приоритет", "select.priority", "sensor.priority_fact")),
                rules = listOf(EnergyRuleConfig("r", "Ночь", executor = EnergyRuleConfig.Executor.HA, haAutomation = "automation.night")))
        val tile = TileEntity("t", EnergyConfig.TYPE, "grid", "Энергоцентр", 0, 0, 1, 1, config = c.writeTo("{}"))
        val found = PanelEntityIds.describe(tile).ids
        assertTrue(found.containsAll(c.entityIds))
        assertTrue(listOf("sensor.backup_voltage", "sensor.cell_2", "select.priority", "sensor.priority_fact", "automation.night", "s.bat2_soc", "s.sun").all { it in found })
        assertEquals(listOf(tile), PanelDependencyIndex(listOf(tile)).affected(listOf("sensor.backup_voltage")))
    }
}
