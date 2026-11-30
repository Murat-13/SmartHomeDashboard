package com.example.smarthomedashboard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Аудит «Энергоцентра», этап C: возможности управления, намерение, подтверждение оборудования и общий арбитр.
 * Положительные сценарии — только с синтетическим транспортом и явным `writeBlockedReason = null`; в сборке блокировка A
 * остаётся (последний тест). Реальному дому — ничего.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterAuditCTest {
    private class Ha : EnergyInputs {
        val states = HashMap<String, String>()
        val attrs = HashMap<String, JSONObject>()
        val updated = HashMap<String, Long>()
        val calls = ArrayList<String>()
        val results = ArrayList<(ServiceCommandResult) -> Unit>()
        override var connected = true
        override val synced get() = connected
        override fun state(id: String) = states[id]
        override fun attributes(id: String) = attrs[id]
        override fun stale(id: String) = false
        override fun updatedAt(id: String) = updated[id]
        fun send(domain: String, service: String, id: String, data: Map<String, Any>, result: (ServiceCommandResult) -> Unit): Boolean {
            calls += "$domain.$service $id $data"; results += result; return true
        }
    }

    private val priority = EnergyControlConfig("p", EnergyControlConfig.Kind.PRIORITY, "Приоритет", "select.priority", policy = EnergyPolicy.PIN, timeoutSec = 20)
    private val current = EnergyControlConfig("i", EnergyControlConfig.Kind.CHARGE_CURRENT, "Ток заряда", "number.charge", min = 1.0, max = 10.0)
    private val force = EnergyControlConfig("f", EnergyControlConfig.Kind.FORCE_CHARGE, "Заряд от сети", "switch.force", policy = EnergyPolicy.CONFIRM)

    private fun config(vararg controls: EnergyControlConfig) = EnergyConfig(controls = controls.toList(), roles = mapOf(
        EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc"))),
        EnergyRoles.GRID_VOLTAGE to EnergyConfig.Role(EnergyRoles.GRID_VOLTAGE, listOf(EnergyConfig.Source("sensor.grid_v"))),
        EnergyRoles.INV_FAULT to EnergyConfig.Role(EnergyRoles.INV_FAULT, listOf(EnergyConfig.Source("sensor.fault")))))

    private fun ha() = Ha().apply {
        states += mapOf("select.priority" to "SBU", "number.charge" to "4", "switch.force" to "off", "sensor.soc" to "60", "sensor.grid_v" to "230", "sensor.fault" to "off")
        attrs["select.priority"] = JSONObject().put("options", JSONArray(listOf("SBU", "UTI")))
        attrs["number.charge"] = JSONObject().put("min", 0).put("max", 10).put("step", 2).put("unit_of_measurement", "A")
    }

    private fun stateOf(config: EnergyConfig, ha: Ha) = EnergyModel.compute(config, EnergyTelemetry.read(config, ha, EnergySourceMemory(), 0), EnergyMemory(), 0, 0)

    private class Clock { var mono = 0L; var wall = 1_796_000_000_000L; var gen = 1; var server: String? = "A" }

    private fun commands(ha: Ha, config: EnergyConfig, clock: Clock = Clock(), state: () -> EnergyState? = { stateOf(config, ha) }) =
        EnergyCommands(ha::send, { ha }, now = { clock.mono }, generation = { clock.gen }, writeBlockedReason = null,
            state = { state() }, server = { clock.server }, wallNow = { clock.wall })

    @Test fun unknownSocGridOrFaultMeansNoCall() {
        val c = config(priority)
        listOf("sensor.soc" to "unavailable", "sensor.grid_v" to "unknown", "sensor.fault" to "unavailable").forEach { (id, value) ->
            val ha = ha(); ha.states[id] = value
            val reason = commands(ha, c).execute(c, priority, "UTI", "вручную")
            assertTrue("$id=$value: $reason", reason!!.startsWith("Нет данных для команды"))
            assertTrue(ha.calls.isEmpty())
        }
        // Авария — тоже отказ.
        val ha = ha(); ha.states["sensor.fault"] = "on"
        assertNotNull(commands(ha, c).execute(c, priority, "UTI", "вручную"))
        assertTrue(ha.calls.isEmpty())
        // Состояние системы ещё не считалось — отказ.
        val none = ha()
        assertNotNull(commands(none, c, state = { null }).execute(c, priority, "UTI", "вручную"))
        assertTrue(none.calls.isEmpty())
    }

    @Test fun safeStopNeedsNoTelemetry() {
        val c = config(force)
        val ha = ha(); ha.states["switch.force"] = "on"; ha.states["sensor.soc"] = "unavailable"; ha.states["sensor.grid_v"] = "unavailable"
        val cmd = commands(ha, c)
        val noData = ha().apply { states["sensor.soc"] = "unavailable" }
        assertTrue("включить без данных — нельзя", commands(noData, c).execute(c, force, "on", "т")!!.startsWith("Нет данных"))
        assertTrue(noData.calls.isEmpty())
        assertNull("выключить — можно всегда", cmd.execute(c, force, "off", "вручную"))
        assertEquals(listOf("switch.turn_off switch.force {}"), ha.calls)
    }

    @Test fun bmsCustomScriptsAndForbiddenAliasesAreClosed() {
        val ha = ha()
        ha.states["number.bms_charge_limit"] = "50"
        ha.attrs["number.bms_charge_limit"] = JSONObject().put("min", 0).put("max", 100).put("step", 1).put("unit_of_measurement", "%")
        val bms = EnergyControlConfig("b", EnergyControlConfig.Kind.TARGET_SOC, "Цель", "number.bms_charge_limit")
        val c = config(bms)
        assertEquals("Записи в BMS запрещены", commands(ha, c).execute(c, bms, "60", "т"))
        // Сущность, которая служит показанием АКБ (здесь — резервный источник заряда), — тоже BMS.
        val limit = EnergyControlConfig("s", EnergyControlConfig.Kind.TARGET_SOC, "Цель", "number.battery_limit")
        val shared = config(limit).let { c -> c.withRole(c.role(EnergyRoles.BAT_SOC).let { r -> r.copy(sources = r.sources + EnergyConfig.Source("number.battery_limit")) }) }
        ha.states["number.battery_limit"] = "90"
        assertEquals("Записи в BMS запрещены", commands(ha, shared).execute(shared, limit, "70", "т"))
        val custom = EnergyControlConfig("x", EnergyControlConfig.Kind.CUSTOM, "Своё", "switch.force")
        assertTrue(commands(ha, config(custom)).execute(config(custom), custom, "on", "т")!!.contains("закрыта"))
        val script = EnergyControlConfig("y", EnergyControlConfig.Kind.LOAD, "Скрипт", "script.boost")
        ha.states["script.boost"] = "off"
        assertTrue(commands(ha, config(script)).execute(config(script), script, "on", "т")!!.contains("Скрипт"))
        // Запрет на сущность в одной функции не обходится второй функцией той же сущности.
        val banned = priority.copy(id = "p2", policy = EnergyPolicy.FORBIDDEN)
        val both = config(priority, banned)
        assertEquals("Эта сущность запрещена в другой функции плитки", commands(ha, both).execute(both, priority, "UTI", "т"))
        assertTrue(ha.calls.isEmpty())
    }

    @Test fun numberStepCountsFromHaMinimumAndUnitMustMatch() {
        val c = config(current)
        val ha = ha()
        val cmd = commands(ha, c)
        assertNull("2 на сетке 0, 2, 4… внутри предела 1–10", cmd.blocked(c, current, "2"))
        assertTrue(cmd.blocked(c, current, "3")!!.startsWith("Шаг значения"))
        assertNotNull("ниже своего предела", cmd.blocked(c, current, "0"))
        ha.attrs["number.charge"]!!.put("unit_of_measurement", "mA")
        assertEquals("Единица «mA» не подходит (нужно A)", cmd.blocked(c, current, "2"))
        ha.attrs["number.charge"]!!.remove("unit_of_measurement")
        assertTrue(cmd.blocked(c, current, "2")!!.contains("не сообщил единицу"))
    }

    @Test fun intentIsRecheckedAfterConfirmation() {
        val c = config(priority)
        val ha = ha()
        val clock = Clock()
        val cmd = commands(ha, c, clock)
        val (intent, refused) = cmd.prepare(c, priority, "UTI")
        assertNull(refused)
        // PIN-функция без PIN — нет.
        assertEquals("Нужен PIN", cmd.commit(intent!!, c, pinVerified = false, initiator = "т"))
        // Пока шёл диалог, функцию перепривязали на другую сущность — нужно новое согласие.
        val rebound = config(priority.copy(entityId = "select.other"))
        assertEquals("Настройки функции изменились — подтвердите заново", cmd.commit(intent, rebound, true, "т"))
        // Политику ослабили — тоже новое согласие.
        assertEquals("Настройки функции изменились — подтвердите заново", cmd.commit(intent, config(priority.copy(policy = EnergyPolicy.FREE)), true, "т"))
        // Связь переподключилась или сервер другой.
        clock.gen = 2
        assertTrue(cmd.commit(intent, c, true, "т")!!.contains("переподключилась"))
        clock.gen = 1; clock.server = "B"
        assertTrue(cmd.commit(intent, c, true, "т")!!.contains("переподключилась"))
        clock.server = "A"
        // Согласие устарело.
        clock.mono += EnergyCommands.INTENT_TTL_MS + 1
        assertEquals("Подтверждение устарело — подтвердите заново", cmd.commit(intent, c, true, "т"))
        assertTrue(ha.calls.isEmpty())
        // Свежее намерение с PIN — одна отправка.
        val (fresh, _) = cmd.prepare(c, priority, "UTI")
        assertNull(cmd.commit(fresh!!, c, true, "т"))
        assertEquals(1, ha.calls.size)
        // Сервер не опознан (карантин) — не готовим даже намерение.
        clock.server = null
        assertEquals("Сервер Home Assistant ещё не опознан", commands(ha(), c, clock).prepare(c, priority, "SBU").second)
    }

    @Test fun ackFactAndRejectionAreSeparate() {
        val c = config(priority)
        val ha = ha()
        val clock = Clock()
        val cmd = commands(ha, c, clock)
        // ACK без факта — ждём, затем «не подтверждено», без повтора.
        cmd.execute(c, priority, "UTI", "т"); ha.results[0](ServiceCommandResult.ACKNOWLEDGED)
        assertEquals(EnergyCommands.Phase.WAITING, cmd.status("main", priority)!!.phase)
        clock.mono += 23_000; cmd.tick()
        assertEquals(EnergyCommands.Phase.UNCONFIRMED, cmd.status("main", priority)!!.phase)
        assertEquals(1, ha.calls.size)
        // Факт раньше ответа: ждём ответ; отказ после совпадения — «результат неясен», а не «выполнено».
        clock.wall += 60_000
        cmd.execute(c, priority, "UTI", "т")
        ha.states["select.priority"] = "UTI"; ha.updated["select.priority"] = clock.wall + 100; cmd.onEntity("select.priority")
        assertEquals(EnergyCommands.Phase.WAITING, cmd.status("main", priority)!!.phase)
        ha.results[1](ServiceCommandResult.REJECTED)
        assertEquals(EnergyCommands.Phase.UNCONFIRMED, cmd.status("main", priority)!!.phase)
        // Факт раньше ответа, потом ACK — выполнено.
        ha.states["select.priority"] = "SBU"; clock.wall += 60_000
        cmd.execute(c, priority, "UTI", "т")
        ha.states["select.priority"] = "UTI"; ha.updated["select.priority"] = clock.wall + 100; cmd.onEntity("select.priority")
        ha.results[2](ServiceCommandResult.ACKNOWLEDGED)
        assertEquals(EnergyCommands.Phase.DONE, cmd.status("main", priority)!!.phase)
        assertTrue(cmd.status("main", priority)!!.reason.contains("отдельного датчика факта нет"))
        // Отрицательный ответ — ошибка.
        ha.states["select.priority"] = "SBU"; clock.wall += 60_000
        cmd.execute(c, priority, "UTI", "т"); ha.results[3](ServiceCommandResult.REJECTED)
        assertEquals(EnergyCommands.Phase.FAILED, cmd.status("main", priority)!!.phase)
    }

    @Test fun foreignOrOldFactAndNewGenerationDoNotFinishCommand() {
        val readback = priority.copy(readbackEntity = "sensor.priority_fact")
        val c = config(readback)
        val ha = ha(); ha.states["sensor.priority_fact"] = "SBU"
        val clock = Clock()
        val cmd = commands(ha, c, clock)
        cmd.execute(c, readback, "UTI", "т"); ha.results[0](ServiceCommandResult.ACKNOWLEDGED)
        // Совпадение по времени раньше отправки (чужое изменение) — не подтверждение.
        ha.states["sensor.priority_fact"] = "UTI"; ha.updated["sensor.priority_fact"] = clock.wall - 5_000
        cmd.onEntity("sensor.priority_fact")
        assertEquals(EnergyCommands.Phase.WAITING, cmd.status("main", readback)!!.phase)
        // Новое соединение: факт этой операции больше не судит.
        clock.gen = 2
        ha.updated["sensor.priority_fact"] = clock.wall + 1_000
        cmd.onEntity("sensor.priority_fact")
        assertNotEquals(EnergyCommands.Phase.DONE, cmd.status("main", readback)!!.phase)
        // Свежий факт своего соединения от отдельного датчика — выполнено, и сказано чем.
        clock.gen = 1
        cmd.disconnected()
        ha.states["sensor.priority_fact"] = "SBU"; clock.wall += 60_000
        cmd.execute(c, readback, "UTI", "т"); ha.results[1](ServiceCommandResult.ACKNOWLEDGED)
        ha.states["sensor.priority_fact"] = "UTI"; ha.updated["sensor.priority_fact"] = clock.wall + 500
        cmd.onEntity("sensor.priority_fact")
        assertEquals(EnergyCommands.Phase.DONE, cmd.status("main", readback)!!.phase)
        assertTrue(cmd.status("main", readback)!!.reason.contains("sensor.priority_fact"))
    }

    @Test fun energyAndLegacyPathsShareOneArbiter() {
        val c = config(priority)
        val ha = ha()
        val legacyState = DashboardDeviceState().apply { singleStates["select.priority"] = "SBU" }
        var legacyCalls = 0
        lateinit var energy: EnergyCommands
        val legacy = DashboardDeviceCommands(legacyState, { _, _, _, _ -> true }, {}, sendOption = { _, _, _ -> legacyCalls++; true },
            externalBusy = { id -> energy.busyEntity(id) })
        energy = EnergyCommands(ha::send, { ha }, foreignPending = { id -> legacy.pendingFor(id) != null }, writeBlockedReason = null,
            state = { stateOf(c, ha) }, server = { "A" })
        // Новый → старый: старая плитка ждёт.
        assertNull(energy.execute(c, priority, "UTI", "т"))
        assertFalse(legacy.selectOption("select.priority", "UTI"))
        assertEquals(0, legacyCalls)
        energy.disconnected()
        // Старый → новый: «Энергоцентр» ждёт.
        assertTrue(legacy.selectOption("select.priority", "UTI"))
        assertEquals("По этой сущности уже ждёт подтверждения другая команда", energy.execute(c, priority, "UTI", "т"))
        // Та же сущность в другой энергосистеме — тоже один ресурс.
        legacy.reset()
        val other = c.copy(systemId = "second")
        assertNull(energy.execute(c, priority, "UTI", "т"))
        assertEquals("По этой сущности уже ждёт подтверждения другая команда", energy.execute(other, priority, "UTI", "т"))
    }

    @Test fun unfinishedCommandIsReportedAfterRestartAndNotRepeated() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = EnergyStore(context, null)
        val c = config(priority)
        val ha = ha()
        fun hub() = EnergyHub().apply {
            io = java.util.concurrent.Executor { it.run() }
            inputs = { ha }
            EnergyHub::class.java.getDeclaredField("store").apply { isAccessible = true }.set(this, store)
            attach(context)
            commands = EnergyCommands(ha::send, { ha }, writeBlockedReason = null, state = { stateOf(c, ha) }, server = { "A" })
            setInstance("A"); setConfigs(listOf(c))
        }
        val first = hub()
        assertNull(first.commands!!.execute(c, priority, "UTI", "вручную"))
        val namespace = EnergyStore.system("A", "main")
        assertNotNull("незавершённое намерение записано", store.get(namespace, EnergyHub.KV_OPEN_COMMAND))
        // Перезапуск панели, пока команда ждала факт: журнал говорит «результат неизвестен», повтора нет.
        val second = hub()
        second.find("main")?.let(second::process)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(store.events(namespace, 0, Long.MAX_VALUE, 10).any { it.title.contains("результат неизвестен") })
        assertNull(store.get(namespace, EnergyHub.KV_OPEN_COMMAND))
        assertEquals(1, ha.calls.size)
        store.close()
    }

    @Test fun productionBuildKeepsObservationInterlock() {
        val c = config(priority)
        val ha = ha()
        val cmd = EnergyCommands(ha::send, { ha }, state = { stateOf(c, ha) })
        assertEquals(EnergyWritePolicy.blockedReason, cmd.execute(c, priority, "UTI", "т"))
        assertEquals(EnergyWritePolicy.blockedReason, cmd.prepare(c, priority, "UTI").second)
        assertTrue(ha.calls.isEmpty())
    }
}
