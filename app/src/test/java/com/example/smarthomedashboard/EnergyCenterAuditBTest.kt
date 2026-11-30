package com.example.smarthomedashboard

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * Аудит «Энергоцентра», этап B (docs/energy-center.md, «Исправления после аудита»): свежесть показаний, смена сервера HA,
 * одна настройка на энергосистему, частичные суммы, единицы и неизвестные поля. Только искусственные данные.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterAuditBTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hour = 3_600_000L
    private val minute = 60_000L

    @After fun after() { PanelAlerts.enabled = true }

    /** Искусственный HA с метками времени last_updated (часы планшета). */
    private class Timed(var now: Long = 1_796_000_000_000L) : EnergyInputs {
        val states = HashMap<String, String>()
        val attrs = HashMap<String, JSONObject>()
        val updated = HashMap<String, Long>()
        override var connected = true
        override val synced get() = connected
        override fun state(id: String) = states[id]
        override fun attributes(id: String) = attrs[id]
        override fun stale(id: String) = false
        override fun updatedAt(id: String) = updated[id]
        override val timed get() = true
        override fun now() = now
        fun set(id: String, value: String, ageMs: Long = 0L) { states[id] = value; updated[id] = now - ageMs }
    }

    private fun role(id: String, entity: String, fresh: EnergyConfig.Freshness = EnergyConfig.Freshness()) =
        id to EnergyConfig.Role(id, listOf(EnergyConfig.Source(entity)), fresh = fresh)

    private fun read(config: EnergyConfig, inputs: EnergyInputs, role: String) =
        EnergyTelemetry.read(config, inputs, EnergySourceMemory(), 0L).of(role)

    // ---- Свежесть (EC-AUD-001) ----

    @Test fun steadySocWithFreshHeartbeatStaysUsableWithoutItIsMarked() {
        val ha = Timed()
        ha.set("sensor.soc", "45", ageMs = 6 * hour)          // число не менялось шесть часов
        val plain = EnergyConfig(roles = mapOf(role(EnergyRoles.BAT_SOC, "sensor.soc")))
        val unconfirmed = read(plain, ha, EnergyRoles.BAT_SOC)
        assertEquals(EnergyQuality.UNCONFIRMED, unconfirmed.quality)
        assertEquals(45.0, unconfirmed.value!!, 0.0)
        assertNull("неподтверждённое не идёт в расчёты", unconfirmed.live)
        assertTrue(unconfirmed.shown)
        assertEquals(6 * hour, unconfirmed.ageMs)

        ha.set("sensor.inverter_heartbeat", "on", ageMs = 2 * minute)
        val withHeartbeat = EnergyConfig(roles = mapOf(role(EnergyRoles.BAT_SOC, "sensor.soc",
            EnergyConfig.Freshness(heartbeat = "sensor.inverter_heartbeat", maxAgeSec = 600))))
        val confirmed = read(withHeartbeat, ha, EnergyRoles.BAT_SOC)
        assertEquals(EnergyQuality.VALID, confirmed.quality)
        assertEquals(45.0, confirmed.live!!, 0.0)

        // Heartbeat замолчал дольше допустимого — значение устарело (установленная просрочка, а не «не подтверждено»).
        ha.updated["sensor.inverter_heartbeat"] = ha.now - 20 * minute
        assertEquals(EnergyQuality.STALE, read(withHeartbeat, ha, EnergyRoles.BAT_SOC).quality)
        // Heartbeat «offline» — устройство не на связи.
        ha.set("sensor.inverter_heartbeat", "offline")
        assertEquals(EnergyQuality.STALE, read(withHeartbeat, ha, EnergyRoles.BAT_SOC).quality)
        // Heartbeat — метка времени: её возраст, а не время обновления сущности.
        ha.set("sensor.inverter_heartbeat", "2026-01-01T00:00:00+00:00")
        assertEquals(EnergyQuality.STALE, read(withHeartbeat, ha, EnergyRoles.BAT_SOC).quality)
    }

    @Test fun deviceTimestampAttributeDecidesFreshness() {
        val ha = Timed()
        ha.set("sensor.grid_v", "230")
        val config = EnergyConfig(roles = mapOf(role(EnergyRoles.GRID_VOLTAGE, "sensor.grid_v",
            EnergyConfig.Freshness(attribute = "measured_at", maxAgeSec = 300))))
        assertEquals("метки нет — не подтверждено", EnergyQuality.UNCONFIRMED, read(config, ha, EnergyRoles.GRID_VOLTAGE).quality)
        ha.attrs["sensor.grid_v"] = JSONObject().put("measured_at", (ha.now - 60_000L) / 1_000.0)
        assertEquals(EnergyQuality.VALID, read(config, ha, EnergyRoles.GRID_VOLTAGE).quality)
        // Свежий снимок HA со старой меткой устройства: устройство не мерило 20 минут.
        ha.attrs["sensor.grid_v"] = JSONObject().put("measured_at", (ha.now - 20 * minute) / 1_000.0)
        assertEquals(EnergyQuality.STALE, read(config, ha, EnergyRoles.GRID_VOLTAGE).quality)
    }

    @Test fun newSnapshotWithOldTimestampDoesNotRefreshAge() {
        val devices = DashboardDeviceState()
        val now = System.currentTimeMillis()
        devices.applySnapshot(listOf(HaEntityState("sensor.soc", "45", JSONObject(), HaStateTimes(updated = now - 6 * hour))))
        val config = EnergyConfig(roles = mapOf(role(EnergyRoles.BAT_SOC, "sensor.soc")))
        val inputs = EnergyInputs.from(HaSession(connected = true, synced = true), devices)
        assertEquals(EnergyQuality.UNCONFIRMED, read(config, inputs, EnergyRoles.BAT_SOC).quality)
        // Переподключение: тот же снимок с той же меткой — значение не становится «свежим».
        devices.markDisconnected()
        devices.applySnapshot(listOf(HaEntityState("sensor.soc", "45", JSONObject(), HaStateTimes(updated = now - 6 * hour))))
        assertEquals(EnergyQuality.UNCONFIRMED, read(config, inputs, EnergyRoles.BAT_SOC).quality)
        // Событие изменения — свидетельство свежести.
        devices.timesChanged("sensor.soc", HaStateTimes(updated = now), firedMs = now)
        devices.entityChanged("sensor.soc", "44", JSONObject())
        assertEquals(EnergyQuality.VALID, read(config, inputs, EnergyRoles.BAT_SOC).quality)
    }

    @Test fun serverClockOffsetIsTakenFromEventTimes() {
        val devices = DashboardDeviceState()
        val now = System.currentTimeMillis()
        // Часы HA отстают на 5 минут: метка «5 минут назад» по часам HA — это «сейчас» по планшету.
        devices.timesChanged("sensor.x", HaStateTimes(updated = now - 5 * minute), firedMs = now - 5 * minute, receivedMs = now + 30)
        devices.entityChanged("sensor.x", "1", JSONObject())
        val inputs = EnergyInputs.from(HaSession(connected = true, synced = true), devices)
        assertTrue(kotlin.math.abs(inputs.updatedAt("sensor.x")!! - now) < 1_000)
    }

    // ---- Хаб: замёрзшее значение, сервер A/B, конфликт плиток, удаление (EC-AUD-001, 004, 017, 033) ----

    private class World(val context: android.content.Context) {
        val ha = Timed()
        var mono = 1_000_000L
        val queued = ArrayList<Runnable>()
        var deferIo = false
        val store = EnergyStore(context, null)
        val hub = EnergyHub().apply {
            io = Executor { if (deferIo) queued += it else it.run() }
            clock = { mono }; wallClock = { ha.now }
            inputs = { ha }
            commands = EnergyCommands({ _, _, _, _, _ -> true }, { ha }, now = { mono })
        }
        init {
            val field = EnergyHub::class.java.getDeclaredField("store"); field.isAccessible = true; field.set(hub, store)
            hub.attach(context)
        }
        fun pass(seconds: Int, systemId: String = "main") {
            repeat(seconds / 10) { mono += 10_000; ha.now += 10_000; hub.find(systemId)?.let(hub::process); shadowOf(Looper.getMainLooper()).idle() }
        }
        fun refresh(vararg ids: String) = ids.forEach { ha.updated[it] = ha.now }
    }

    private fun live(systemId: String = "main", base: EnergyConfig = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 10.0)))) =
        base.copy(systemId = systemId, roles = base.catalog().associate { it.id to EnergyConfig.Role(it.id, listOf(EnergyConfig.Source("s.${it.id}"))) })

    private fun day(w: World) = mapOf("grid_voltage" to "230", "grid_power" to "0", "pv_power" to "3000", "house_power" to "1000", "bat_power" to "2000",
        "bat_soc" to "60").forEach { (k, v) -> w.ha.set("s.$k", v) }

    @Test fun frozenSocIsNotRecordedAndDoesNotFeedAlerts() {
        PanelAlerts.enabled = false
        val w = World(context)
        w.hub.setInstance("A")
        w.hub.setConfigs(listOf(live()))
        day(w)
        w.ha.set("s.bat_soc", "18", ageMs = 6 * hour)    // SOC застыл на 18 %
        w.pass(60)
        val plant = w.hub.find("main")!!
        assertNull(plant.state!!.battery.soc.live)
        assertFalse("низкий заряд по застывшему числу не объявляется", plant.alerts.active(EnergyEvent.SOC_LOW))
        // Мощность живая — пишется, заряд — нет.
        var soc: List<EnergyStore.Point>? = null
        w.hub.series("main", EnergyRecorder.SOC, w.ha.now - hour, w.ha.now, 60) { soc = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(soc!!.isEmpty())
    }

    @Test fun serverSwitchQuarantinesThenForgetsPreviousServer() {
        PanelAlerts.enabled = false
        val w = World(context)
        w.hub.setInstance("A")
        w.hub.setConfigs(listOf(live()))
        day(w)
        repeat(36) { w.refresh(*w.ha.states.keys.toTypedArray()); w.pass(10) }
        assertEquals(0.3, w.hub.today("main").getValue(EnergyRecorder.E_PV), 0.01)

        // Новая сессия: сервер не опознан — ничего не пишется, но показывается.
        w.hub.setInstance(null)
        repeat(36) { w.refresh(*w.ha.states.keys.toTypedArray()); w.pass(10) }
        var pointsA: List<EnergyStore.Point>? = null
        w.hub.series("main", EnergyRecorder.PV, w.ha.now - 2 * hour, w.ha.now, 120) { pointsA = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("в карантине история недоступна", pointsA!!.isEmpty())
        assertNotNull(w.hub.find("main")!!.state)

        // Другой сервер с теми же entity_id: сутки, оповещения и память — с нуля; опоздавший прогноз A отброшен.
        w.deferIo = true
        w.hub.setInstance("A")
        w.hub.find("main")!!.let { w.hub.process(it) }
        w.hub.setInstance("B")
        w.deferIo = false
        w.queued.toList().forEach { it.run() }; w.queued.clear()
        shadowOf(Looper.getMainLooper()).idle()
        val plant = w.hub.find("main")!!
        assertNull(plant.nightForecast)
        assertTrue(w.hub.today("main").isEmpty())
        repeat(36) { w.refresh(*w.ha.states.keys.toTypedArray()); w.pass(10) }
        assertEquals(0.3, w.hub.today("main").getValue(EnergyRecorder.E_PV), 0.01)
        // Пространства имён не смешались: у A своя энергия за сутки, у B — своя.
        val day = EnergyRecorder().dayOf(w.ha.now)
        assertEquals(0.3, w.store.energy(EnergyStore.system("B", "main"), day, day).getValue(EnergyRecorder.E_PV).first, 0.02)
        assertEquals(0.3, w.store.energy(EnergyStore.system("A", "main"), day, day).getValue(EnergyRecorder.E_PV).first, 0.02)
        w.store.close()
    }

    @Test fun conflictingTilesStopRecordingAndRenderingDoesNotMoveSystemMemory() {
        PanelAlerts.enabled = false
        val w = World(context)
        w.hub.setInstance("A")
        val first = live()
        val second = first.copy(grid = first.grid.copy(returnConfirmSec = 600))
        w.hub.setConfigs(listOf(first, second))
        day(w)
        w.pass(60)
        val plant = w.hub.find("main")!!
        assertNotNull(plant.conflict)
        assertTrue(w.hub.today("main").isEmpty())
        assertTrue(w.hub.state(second).conflicts.any { it.contains("настроены по-разному") })
        // Порядок плиток не меняет ведущую: перестановка даёт тот же конфликт, без тихой смены.
        w.hub.setConfigs(listOf(second, first))
        assertNotNull(w.hub.find("main")!!.conflict)
        // Вид у плиток может различаться — это не конфликт.
        w.hub.setConfigs(listOf(first, first.copy(display = first.display.copy(fps = EnergyConfig.Fps.F15, hint = false))))
        assertNull(w.hub.find("main")!!.conflict)

        // Плитка рисует сколько угодно раз — выдержка возврата сети в памяти системы не сдвигается.
        w.ha.set("s.grid_voltage", "0"); w.pass(10)
        assertEquals(EnergyState.GridStatus.ABSENT, plant.memory.gridTracker.status)
        w.ha.set("s.grid_voltage", "230")
        repeat(50) { w.hub.state(first) }
        assertEquals(EnergyState.GridStatus.ABSENT, plant.memory.gridTracker.status)
        assertNull(plant.memory.gridTracker.nextCheckAt)
    }

    @Test fun gridReturnIsConfirmedWhenHoldEndsWithoutNewEvent() {
        PanelAlerts.enabled = false
        val w = World(context)
        w.hub.setInstance("A")
        w.hub.setConfigs(listOf(live()))
        var changed = 0
        w.hub.onChanged = { changed++ }
        day(w)
        w.pass(20)
        w.ha.set("s.grid_voltage", "0"); w.pass(10)
        val plant = w.hub.find("main")!!
        assertEquals(EnergyState.GridStatus.ABSENT, plant.state!!.grid.status)
        // Сеть вернулась: одно событие, дальше — ни событий, ни такта хаба (он раз в 10 с).
        w.mono += 1_000; w.ha.now += 1_000
        w.ha.set("s.grid_voltage", "230"); w.hub.onEntity("s.grid_voltage")
        shadowOf(Looper.getMainLooper()).idleFor(1_100, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("выдержка возврата идёт", EnergyState.GridStatus.ABSENT, plant.state!!.grid.status)
        val before = changed
        w.mono += 5_500; w.ha.now += 5_500
        shadowOf(Looper.getMainLooper()).idleFor(5_500, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("подтверждено по окончании выдержки", EnergyState.GridStatus.PRESENT, plant.state!!.grid.status)
        assertTrue("плиткам сказано перерисоваться", changed > before)
    }

    @Test fun removingLastTileFlushesPendingHistory() {
        PanelAlerts.enabled = false
        val w = World(context)
        w.hub.setInstance("A")
        w.hub.setConfigs(listOf(live()))
        day(w)
        w.pass(20)     // меньше интервала записи: всё ещё в памяти
        w.hub.setConfigs(emptyList())
        assertNull(w.hub.find("main"))
        assertNotNull("недописанное попало в базу", w.store.lastSample(EnergyStore.system("A", "main"), EnergyRecorder.PV))
        w.store.close()
    }

    @Test fun changedSensorsStartNewMappingEpoch() {
        PanelAlerts.enabled = false
        val w = World(context)
        w.hub.setInstance("A")
        val config = live()
        w.hub.setConfigs(listOf(config))
        day(w)
        w.pass(60)
        val before = w.hub.find("main")!!.generation
        w.hub.setConfigs(listOf(config.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("s.other_soc"))))))
        assertTrue("другие датчики — новая эпоха: память и обучение заново", w.hub.find("main")!!.generation > before)
        assertNull(w.hub.find("main")!!.state)
        w.store.close()
    }

    // ---- Частичные суммы, единицы, ячейки и аварии (EC-AUD-020, 021, 030) ----

    private class Plain(val values: Map<String, String>) : EnergyInputs {
        override val connected = true
        override val synced = true
        override fun state(id: String) = values[id]
        override fun attributes(id: String): JSONObject? = null
        override fun stale(id: String) = false
    }

    private fun model(config: EnergyConfig, values: Map<String, String>) =
        EnergyModel.compute(config, EnergyTelemetry.read(config, Plain(values), EnergySourceMemory(), 0), EnergyMemory(), 0, 0, source = Plain(values))

    @Test fun oneOfTwoMpptIsPartialAndOneSensorOnTwoInputsCountsOnce() {
        val config = EnergyConfig(mpptCount = 2, roles = mapOf(role(EnergyRoles.pv(1, "power"), "s.p1")))
        val one = model(config, mapOf("s.p1" to "1440"))
        assertEquals(EnergyQuality.PARTIAL, one.pv.power.quality)
        assertEquals("1 из 2 входов", one.pv.power.reason)
        assertNull("частичное солнце не годится автоматике", one.pv.power.live)
        val both = config.withRole(EnergyConfig.Role(EnergyRoles.pv(2, "power"), listOf(EnergyConfig.Source("s.p2"))))
        assertEquals(EnergyQuality.VALID, model(both, mapOf("s.p1" to "1440", "s.p2" to "560")).pv.power.quality)
        assertEquals(2000.0, model(both, mapOf("s.p1" to "1440", "s.p2" to "560")).pv.power.value!!, 0.0)
        val dup = config.withRole(EnergyConfig.Role(EnergyRoles.pv(2, "power"), listOf(EnergyConfig.Source("s.p1"))))
        val twice = model(dup, mapOf("s.p1" to "1440"))
        assertEquals("один датчик в сумме один раз", 1440.0, twice.pv.power.value!!, 0.0)
        assertEquals(EnergyQuality.PARTIAL, twice.pv.power.quality)
        assertTrue(twice.conflicts.any { it.contains("на одном датчике") })
    }

    @Test fun siPrefixesKeepTheirCase() {
        fun watts(raw: String, unit: String) = EnergyTelemetry.parse(EnergyRoles.Kind.POWER, raw, unit, false)
        assertEquals(0.001, watts("1", "mW").value!!, 1e-12)
        assertEquals(1e6, watts("1", "MW").value!!, 0.0)
        assertEquals(1_000.0, watts("1", "kW").value!!, 0.0)
        assertEquals(1_000.0, watts("1", "KW").value!!, 0.0)
        assertEquals(EnergyQuality.INVALID, watts("1", "mw").quality)
        assertEquals(EnergyQuality.INVALID, watts("1", "VA").quality)
        assertEquals(0.001, EnergyTelemetry.parse(EnergyRoles.Kind.CURRENT, "1", "mA", false).value!!, 1e-12)
        assertEquals(1.0, EnergyTelemetry.parse(EnergyRoles.Kind.ENERGY, "1", "kWh", false).value!!, 0.0)
        assertEquals(1_000.0, EnergyTelemetry.parse(EnergyRoles.Kind.ENERGY, "1", "MWh", false).value!!, 0.0)
        assertEquals(0.001, EnergyTelemetry.parse(EnergyRoles.Kind.ENERGY, "1", "Wh", false).value!!, 1e-12)
        assertEquals(1_000.0, EnergyTelemetry.parse(EnergyRoles.Kind.POWER, "1", "кВт", false).value!!, 0.0)
        // Роль: огромная мощность и заметно отрицательное солнце — ошибка, а не «в порядке».
        val pv = EnergyConfig(roles = mapOf(role(EnergyRoles.PV_POWER, "s.pv")))
        assertEquals(EnergyQuality.INVALID, EnergyTelemetry.read(pv, Plain(mapOf("s.pv" to "-900")), EnergySourceMemory(), 0).of(EnergyRoles.PV_POWER).quality)
        assertEquals(EnergyQuality.VALID, EnergyTelemetry.read(pv, Plain(mapOf("s.pv" to "-20")), EnergySourceMemory(), 0).of(EnergyRoles.PV_POWER).quality)
        assertEquals(EnergyQuality.INVALID, EnergyTelemetry.read(pv, Plain(mapOf("s.pv" to "5000000")), EnergySourceMemory(), 0).of(EnergyRoles.PV_POWER).quality)
        val grid = EnergyConfig(roles = mapOf(role(EnergyRoles.GRID_POWER, "s.g")))
        assertEquals(EnergyQuality.VALID, EnergyTelemetry.read(grid, Plain(mapOf("s.g" to "-3000")), EnergySourceMemory(), 0).of(EnergyRoles.GRID_POWER).quality)
    }

    @Test fun cellMinAboveMaxIsReportedNotImbalanceAndLostFaultSensorIsUnknown() {
        val config = EnergyConfig(roles = mapOf(role(EnergyRoles.BAT_CELL_MIN, "s.lo"), role(EnergyRoles.BAT_CELL_MAX, "s.hi"),
            role(EnergyRoles.INV_FAULT, "s.fault")))
        val swapped = model(config, mapOf("s.lo" to "3.60", "s.hi" to "3.30", "s.fault" to "off"))
        assertNull(swapped.battery.cellDeltaMv)
        assertTrue(swapped.conflicts.any { it.contains("минимум ячейки больше максимума") })
        assertFalse(swapped.inverter.faultUnknown)

        val engine = EnergyAlertEngine()
        val fast = EnergyConfig()
        engine.evaluate(model(config, mapOf("s.lo" to "3.3", "s.hi" to "3.31", "s.fault" to "off")), fast, null, null, 0, false)
        engine.evaluate(model(config, mapOf("s.lo" to "3.3", "s.hi" to "3.31", "s.fault" to "on")), fast, null, null, 1_000, false)
        assertTrue(engine.active(EnergyEvent.FAULT))
        // Датчик аварии пропал при живом HA: авария не «снята», событие «нет данных» поднято.
        val lost = model(config, mapOf("s.lo" to "3.3", "s.hi" to "3.31", "s.fault" to "unavailable"))
        assertTrue(lost.inverter.faultUnknown)
        val fired = engine.evaluate(lost, fast, null, null, 2_000, false)
        assertTrue(engine.active(EnergyEvent.FAULT))
        assertTrue(fired.none { it.recovery && it.event == EnergyEvent.FAULT })
        assertTrue(engine.active(EnergyEvent.DATA_LOST))
    }

    // ---- Неизвестные поля и импорт (EC-AUD-036) ----

    @Test fun unknownNestedFieldsSurviveSave() {
        val raw = JSONObject().put("version", 1).put("future_root", 7)
            .put("roles", JSONObject().put(EnergyRoles.BAT_SOC, JSONObject().put("future_role", "x")
                .put("sources", org.json.JSONArray().put(JSONObject().put("entity_id", "s.soc").put("future_flag", true)))))
            .put("topology", JSONObject().put("future_topology", 1).put("batteries", org.json.JSONArray().put(JSONObject().put("id", "b1").put("future_bat", 2))))
            .put("rules", org.json.JSONArray().put(JSONObject().put("id", "r1").put("name", "R").put("future_rule", "keep")))
            .put("grid", JSONObject().put("future_grid", 3))
        val config = EnergyConfig.fromJson(raw)
        val saved = config.copy(inverterName = "Новое имя").toJson()
        assertEquals(7, saved.getInt("future_root"))
        val soc = saved.getJSONObject("roles").getJSONObject(EnergyRoles.BAT_SOC)
        assertEquals("x", soc.getString("future_role"))
        assertTrue(soc.getJSONArray("sources").getJSONObject(0).getBoolean("future_flag"))
        assertEquals(1, saved.getJSONObject("topology").getInt("future_topology"))
        assertEquals(2, saved.getJSONObject("topology").getJSONArray("batteries").getJSONObject(0).getInt("future_bat"))
        assertEquals("keep", saved.getJSONArray("rules").getJSONObject(0).getString("future_rule"))
        assertEquals(3, saved.getJSONObject("grid").getInt("future_grid"))
        // Свежесть роли переживает запись и чтение.
        val fresh = config.withRole(config.role(EnergyRoles.BAT_SOC).copy(fresh = EnergyConfig.Freshness("binary_sensor.hb", "", 900)))
        assertEquals(EnergyConfig.Freshness("binary_sensor.hb", "", 900), EnergyConfig.fromJson(fresh.toJson()).role(EnergyRoles.BAT_SOC).fresh)
        assertTrue("heartbeat — зависимость плитки", "binary_sensor.hb" in fresh.entityIds)
    }

    @Test fun systemSettingsOfAnotherTileKeepItsOwnLook() {
        val a = live().copy(display = EnergyConfig.Display(fps = EnergyConfig.Fps.F15, hint = false))
        val b = live().copy(grid = EnergyConfig.GridRules(lowWarnV = 205.0))
        val synced = a.withSystemOf(b)
        assertEquals(b.systemPart(), synced.systemPart())
        assertEquals(a.display, synced.display)
    }
}
