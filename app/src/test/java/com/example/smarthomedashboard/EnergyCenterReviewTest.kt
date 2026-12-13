package com.example.smarthomedashboard

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.TimeZone
import java.util.concurrent.Executor

/**
 * Перепроверка 0.9.84 (Codex, 01.12.2026, EC-REV-001…014): сценарии взяты из его диагностических тестов и переведены
 * в регрессионные — до исправлений каждый падал.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterReviewTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val utc = TimeZone.getTimeZone("UTC")

    private class Inputs : EnergyInputs {
        var timedNow: (() -> Long)? = null
        override val timed get() = timedNow != null
        override fun now() = timedNow?.invoke() ?: System.currentTimeMillis()
        val states = mutableMapOf<String, String>()
        val attrs = mutableMapOf<String, JSONObject>()
        val timestamps = mutableMapOf<String, Long>()
        override val connected = true
        override val synced = true
        override fun state(id: String) = states[id]
        override fun attributes(id: String) = attrs[id]
        override fun stale(id: String) = false
        override fun updatedAt(id: String) = timestamps[id]
    }

    private fun flat(watts: Double) = EnergyForecast.Profile((0..23).associateWith { watts to 3 })

    // ---- EC-REV-001 ----

    @Test fun socSteadyForDaysOnGridIsConfirmedByWholeHistory() {
        val wall = 100 * day
        val age = 3 * day
        val soc = EnergyMeasure(100.0, quality = EnergyQuality.UNCONFIRMED, reason = "не обновлялось 3 сут", ageMs = age)
        val power = EnergyMeasure(0.0, quality = EnergyQuality.VALID)
        fun check(e: EnergySocEvidence?, grid: EnergyState.GridStatus? = EnergyState.GridStatus.PRESENT) =
            EnergyModel.steadySoc(soc, power, 14.3, e, wall, grid)
        val quiet = EnergySocEvidence(wall - age, wall, kwh = 0.03, coveredMs = age - 5 * minute)
        // Трое суток от сети, через АКБ почти ничего не прошло — заряд и не должен был меняться.
        val ok = check(quiet)
        assertEquals(EnergyQuality.VALID, ok.quality)
        assertTrue(ok.reason, ok.reason.contains("дом от сети") && ok.reason.contains("0,03 кВт·ч"))
        // Сеть пропадала на 40 мин — дом жил от АКБ, а заряд не сдвинулся: датчик завис.
        val outage = check(quiet.copy(gridAbsentMs = 40 * minute))
        assertNull(outage.live); assertTrue(outage.reason, outage.reason.contains("сети не было"))
        // Напряжение АКБ ходило 50–55 В — батарея работала.
        assertNull(check(quiet.copy(vMin = 50.0, vMax = 55.0)).live)
        // Спокойное напряжение (поддержка заряда) — не помеха.
        assertEquals(EnergyQuality.VALID, check(quiet.copy(vMin = 53.3, vMax = 54.4)).quality)
        // Баланс инвертора: дом брал больше, чем давала сеть, — АКБ работала, хоть датчик её мощности и молчал.
        assertNull(check(quiet.copy(balanceKwh = 0.5)).live)
        // Через АКБ прошло больше 1 % ёмкости — заряд должен был измениться.
        assertNull(check(quiet.copy(kwh = 0.5)).live)
        // История покрывает не всё: непокрытые 13 ч одним показанием не подтвердить.
        assertNull(check(quiet.copy(coveredMs = age - 13 * hour)).live)
        // История другого периода (до прежнего значения заряда) не считается.
        assertNull(check(quiet.copy(fromWall = wall - age - hour)).live)
    }

    @Test fun oldSocIsNotConfirmedByInstantaneousZero() {
        val power = EnergyMeasure(0.0, quality = EnergyQuality.VALID)
        fun soc(age: Long) = EnergyMeasure(60.0, quality = EnergyQuality.UNCONFIRMED, reason = "не обновлялось", ageMs = age)
        // Неделя без обновления: одно свежее «0 Вт» не говорит, что было все эти дни.
        assertNull(EnergyModel.steadySoc(soc(7 * day), power, 10.0).live)
        assertNull(EnergyModel.steadySoc(soc(EnergyModel.STEADY_SOC_MAX_MS + 1), power, 10.0).live)
        // Случай с настоящего дома (5,5 ч в покое) по-прежнему подтверждается.
        assertEquals(60.0, EnergyModel.steadySoc(soc(11 * hour / 2), power, 10.0).live!!, 0.0)
    }

    // ---- EC-REV-009 ----

    @Test fun forecastCountsLoadOverDischargeLimitAsUnserved() {
        val rules = EnergyConfig.BatteryRules(reservePct = 30.0, maxDischargeW = 1_000.0)
        val result = EnergyForecast.simulate(80.0, 10.0, rules, flat(3_000.0), flat(0.0), hour, 2 * hour, utc, false)!!
        assertEquals(70.0, result.soc.last(), 1e-8)
        // 3 кВт нужно, АКБ выдаёт 1 кВт: 2 кВт·ч дом не получит, хотя до резерва заряд не дошёл.
        assertEquals(2.0, result.unservedKwh, 1e-8)
        assertEquals(2.0, result.deficitKwh, 1e-8)
        // Без предела мощности — недоданного нет.
        val free = EnergyForecast.simulate(80.0, 10.0, EnergyConfig.BatteryRules(reservePct = 30.0), flat(3_000.0), flat(0.0), hour, 2 * hour, utc, false)!!
        assertEquals(0.0, free.unservedKwh, 1e-8)
    }

    // ---- EC-REV-002, 005: команды (за блокировкой A; проверяется на синтетическом исполнителе) ----

    private class ControlWorld(kind: EnergyControlConfig.Kind, withFault: Boolean = false) {
        val source = Inputs().apply {
            states += mapOf("select.mode" to "a", "sensor.fact" to "a", "sensor.soc" to "60", "sensor.grid" to "230", "sensor.fault" to "0")
            attrs["select.mode"] = JSONObject().put("options", JSONArray(listOf("a", "b")))
        }
        val control = EnergyControlConfig("p", kind, "Режим", "select.mode", readbackEntity = "sensor.fact")
        val config = EnergyConfig(controls = listOf(control), roles = mapOf(
            EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc"))),
            EnergyRoles.GRID_VOLTAGE to EnergyConfig.Role(EnergyRoles.GRID_VOLTAGE, listOf(EnergyConfig.Source("sensor.grid")))) +
            (if (withFault) mapOf(EnergyRoles.INV_FAULT to EnergyConfig.Role(EnergyRoles.INV_FAULT, listOf(EnergyConfig.Source("sensor.fault")))) else emptyMap()))
        val calls = mutableListOf<(ServiceCommandResult) -> Unit>()
        fun command() = EnergyCommands(
            send = { _, _, _, _, result -> calls.add(result); true }, inputs = { source }, writeBlockedReason = null, server = { "A" },
            wallNow = { 1_000L }, state = {
                EnergyModel.compute(config, EnergyTelemetry.read(config, source, EnergySourceMemory(), 0), EnergyMemory(), 0, 0)
            })
    }

    @Test fun noFaultIsNotAssumedWithoutFaultSensor() {
        val bare = ControlWorld(EnergyControlConfig.Kind.PRIORITY)
        assertNotNull("Нет ни одного датчика аварии", bare.command().blocked(bare.config, bare.control, "b"))
        val watched = ControlWorld(EnergyControlConfig.Kind.PRIORITY, withFault = true)
        assertNull(watched.command().blocked(watched.config, watched.control, "b"))
    }

    @Test fun readbackWithoutTimestampDoesNotConfirm() {
        val w = ControlWorld(EnergyControlConfig.Kind.DAY_NIGHT)
        val cmd = w.command()
        assertNull(cmd.execute(w.config, w.control, "b", "test"))
        w.source.states["sensor.fact"] = "b"
        cmd.onEntity("sensor.fact")
        w.calls.single()(ServiceCommandResult.ACKNOWLEDGED)
        assertNotEquals(EnergyCommands.Phase.DONE, cmd.status("main", w.control)?.phase)
    }

    @Test fun readbackRevertedBeforeAckDoesNotConfirmButFreshMatchDoes() {
        val w = ControlWorld(EnergyControlConfig.Kind.DAY_NIGHT)
        val cmd = w.command()
        assertNull(cmd.execute(w.config, w.control, "b", "test"))
        w.source.states["sensor.fact"] = "b"; w.source.timestamps["sensor.fact"] = 1_001L
        cmd.onEntity("sensor.fact")
        w.source.states["sensor.fact"] = "a"; w.source.timestamps["sensor.fact"] = 1_002L
        cmd.onEntity("sensor.fact")
        w.calls.single()(ServiceCommandResult.ACKNOWLEDGED)
        assertNotEquals(EnergyCommands.Phase.DONE, cmd.status("main", w.control)?.phase)
        // Факт вернулся к цели после ответа HA — теперь «выполнено».
        w.source.states["sensor.fact"] = "b"; w.source.timestamps["sensor.fact"] = 1_003L
        cmd.onEntity("sensor.fact")
        assertEquals(EnergyCommands.Phase.DONE, cmd.status("main", w.control)?.phase)
    }

    // ---- EC-REV-012 ----

    @Test fun gridReturnWaitsWhileStatusIsUnknown() {
        val config = EnergyConfig(alerts = EnergyAlertConfig().with(EnergyEvent.GRID_BACK,
            EnergyAlertRule(enabled = true, sound = true, delaySec = 60, night = false)))
        val base = EnergyModel.compute(config, EnergyTelemetry.read(config, Inputs(), EnergySourceMemory(), 0), EnergyMemory(), 0, 0)
        val engine = EnergyAlertEngine()
        fun evaluate(status: EnergyState.GridStatus, now: Long) =
            engine.evaluate(base.copy(grid = base.grid.copy(status = status)), config, null, null, now, false).any { it.event == EnergyEvent.GRID_BACK }
        val present = EnergyState.GridStatus.PRESENT
        evaluate(present, 0)
        evaluate(EnergyState.GridStatus.ABSENT, 1_000)
        evaluate(present, 2_000)
        assertFalse("Неизвестный статус — не «вернулась»", evaluate(EnergyState.GridStatus.UNKNOWN, 62_000))
        // Сеть снова подтверждена: выдержка заново — «вернулась» через 60 с от подтверждения, не раньше.
        assertFalse(evaluate(present, 70_000))
        assertFalse(evaluate(present, 120_000))
        assertTrue(evaluate(present, 130_000))
        assertFalse("Один раз", evaluate(present, 200_000))
    }

    // ---- EC-REV-006, 007 ----

    @Test fun yamlRefusesGridConditionThatPanelJudgesByVoltageToo() {
        val w = ControlWorld(EnergyControlConfig.Kind.DAY_NIGHT)
        val condition = EnergyRuleConfig.Condition(EnergyRuleConfig.GRID, false, 0.5)
        val rule = EnergyRuleConfig("r", "Проверка", controlId = w.control.id, value = "b", conditions = listOf(condition))
        val withVoltage = w.config.withRole(EnergyConfig.Role(EnergyRoles.GRID_PRESENT, listOf(EnergyConfig.Source("binary_sensor.grid"))))
        assertNull(EnergyYaml.compile(rule, withVoltage) { null }.text)
        // Только датчик «вкл/выкл»: YAML выдаётся и ждёт ту же выдержку возврата, что панель.
        val bare = withVoltage.copy(roles = withVoltage.roles - EnergyRoles.GRID_VOLTAGE)
        val text = EnergyYaml.compile(rule, bare) { null }.text
        assertNotNull(text)
        assertTrue(text!!, text.contains("seconds: ${bare.grid.returnConfirmSec}"))
    }

    @Test fun shorterCooldownNeedsNewApproval() {
        val saved = EnergyRuleConfig("r", "Проверка", controlId = "p", value = "b", cooldownMin = 60).armedNow()
        assertTrue(saved.effectiveArmed)
        assertFalse(saved.copy(cooldownMin = 5).effectiveArmed)
        assertTrue("Имя на разрешение не влияет", saved.copy(name = "Другое").effectiveArmed)
    }

    // ---- EC-REV-008, 010, 011: Hub с базой ----

    private class DbWorld(extraRoles: Map<String, EnergyConfig.Role> = emptyMap()) : AutoCloseable {
        private val context = ApplicationProvider.getApplicationContext<Context>()
        val wallBase = 20 * 86_400_000L
        var wall = wallBase
        var mono = 1_000_000L
        val source = Inputs().apply { states += mapOf("sensor.pv" to "3000", "sensor.soc" to "60") }
        val db = EnergyStore(context, null)
        val namespace = EnergyStore.system("A", "main")
        val hub = EnergyHub().apply {
            io = Executor { it.run() }
            clock = { mono }; wallClock = { wall }; inputs = { source }
            zone = TimeZone.getTimeZone("UTC")
        }
        init {
            PanelAlerts.enabled = false
            EnergyHub::class.java.getDeclaredField("store").apply { isAccessible = true }.set(hub, db)
            hub.attach(context)
        }
        val config = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 10.0)), roles = mapOf(
            EnergyRoles.PV_POWER to EnergyConfig.Role(EnergyRoles.PV_POWER, listOf(EnergyConfig.Source("sensor.pv"))),
            EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc")))) + extraRoles)
        val plant get() = hub.find("main")!!
        fun start() { hub.setInstance("A"); hub.setConfigs(listOf(config)); process() }
        fun process() { hub.process(plant); idle() }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        override fun close() { hub.setConfigs(emptyList()); hub.release(); db.close(); PanelAlerts.enabled = true }
    }

    @Test fun lateBackfillReplyDoesNotRestoreClearedHistory() {
        DbWorld().use { w ->
            w.db.write(w.namespace, listOf(EnergyStore.Sample(EnergyRecorder.PV, w.wallBase - 20 * minute, 2_000.0)), emptyList(), emptyList())
            w.source.states.remove("sensor.pv")
            var reply: ((Any?) -> Unit)? = null
            w.hub.reader = { _, _, onResult -> reply = onResult }
            w.start()
            assertNotNull("Запрос истории HA ушёл", reply)
            var cleared = false
            w.hub.clearHistory("main") { cleared = it }; w.idle()
            assertTrue(cleared)
            val old = JSONArray().put(JSONObject().put("lc", (w.wallBase - 10 * minute) / 1000.0).put("s", "2000"))
            reply!!(JSONObject().put("sensor.pv", old)); w.idle()
            assertNull("История остаётся очищенной", w.db.lastSample(w.namespace, EnergyRecorder.PV))
        }
    }

    @Test fun lostSocDropsForecastAtOnce() {
        DbWorld().use { w ->
            w.start()
            w.plant.nightForecast = EnergyForecast.simulate(80.0, 10.0, EnergyConfig.BatteryRules(), flat(600.0), flat(0.0), w.wall, w.wall + hour, utc, false)!!
            w.source.states.remove("sensor.soc")
            w.mono += 1_000; w.wall += 1_000
            w.process()
            assertNull(w.plant.state?.battery?.soc?.live)
            assertNull("Прогноз снят сразу, не в следующий получасовой такт", w.plant.nightForecast)
        }
    }

    private fun idleBattery(w: DbWorld, from: Long, to: Long) {
        val minutes = (from / minute until to / minute).map { EnergyStore.Bucket(EnergyRecorder.BATTERY, it * minute, 0.0, 0.0, 0.0, minute, 1) }
        w.db.write(w.namespace, emptyList(), minutes, emptyList())
    }

    private fun steadyWorld(): DbWorld = DbWorld(mapOf(EnergyRoles.BAT_POWER to EnergyConfig.Role(EnergyRoles.BAT_POWER, listOf(EnergyConfig.Source("sensor.bat"))))).apply {
        source.timedNow = { wall }
        source.states["sensor.bat"] = "0"; source.timestamps["sensor.bat"] = wall
        source.states["sensor.pv"] = "0"; source.timestamps["sensor.pv"] = wall
        source.timestamps["sensor.soc"] = wall - 2 * 86_400_000L
    }

    @Test fun hubConfirmsSocSteadyForDaysByRecordedHistory() {
        steadyWorld().use { w ->
            idleBattery(w, w.wall - 2 * day, w.wall)
            w.start()
            w.mono += 1_000; w.process()
            val soc = w.plant.state!!.battery.soc
            assertEquals(soc.reason, 60.0, soc.live!!, 0.0)
        }
    }

    @Test fun hubSeesBatteryWorkByInverterBalanceWhenBatterySensorIsSilent() {
        steadyWorld().use { w ->
            idleBattery(w, w.wall - 2 * day, w.wall)
            // Час назад дом брал 1,5 кВт, а из сети не шло ничего: дом кормила АКБ (её датчик мощности показывал 0).
            val start = w.wall - 3 * hour
            val house = (0 until 60).map { EnergyStore.Bucket(EnergyRecorder.HOUSE, start + it * minute, 1500.0, 1500.0, 1500.0, minute, 1) }
            val grid = (0 until 60).map { EnergyStore.Bucket(EnergyRecorder.GRID, start + it * minute, 0.0, 0.0, 0.0, minute, 1) }
            w.db.write(w.namespace, emptyList(), house + grid, emptyList())
            w.start()
            w.mono += 1_000; w.process()
            val soc = w.plant.state!!.battery.soc
            assertNull(soc.reason, soc.live)
            assertTrue(soc.reason, soc.reason.contains("по сети и дому"))
        }
    }

    @Test fun hubKeepsSocWhenHouseRunsFromGridWithInverterLosses() {
        steadyWorld().use { w ->
            idleBattery(w, w.wall - 2 * day, w.wall)
            // Обычный день от сети: из сети на 60 Вт больше, чем ушло в дом, — это потери инвертора, не заряд.
            val start = w.wall - 2 * day
            val minutes = (0 until 2 * 1440).flatMap { listOf(
                EnergyStore.Bucket(EnergyRecorder.HOUSE, start + it * minute, 800.0, 800.0, 800.0, minute, 1),
                EnergyStore.Bucket(EnergyRecorder.GRID, start + it * minute, 860.0, 860.0, 860.0, minute, 1)) }
            w.db.write(w.namespace, emptyList(), minutes, emptyList())
            w.start()
            w.mono += 1_000; w.process()
            assertEquals(60.0, w.plant.state!!.battery.soc.live!!, 0.0)
        }
    }

    /** Энергия АКБ по минутам: [watts] — мощность в каждую минуту (+ заряд, − разряд). */
    private fun batteryEnergy(w: DbWorld, from: Long, watts: (Int) -> Double) {
        val n = ((w.wall - from) / minute).toInt()
        val rows = (0 until n).map { i ->
            val p = watts(i)
            EnergyStore.EnergyMinute(if (p >= 0) EnergyRecorder.E_CHARGE else EnergyRecorder.E_DISCHARGE, from + i * minute,
                kotlin.math.abs(p) * minute / 3_600_000.0 / 1_000.0, minute, 0L, day, "test")
        }
        w.db.write(w.namespace, emptyList(), emptyList(), rows)
    }

    @Test fun smallFlowsBothWaysCancelOutAndSocStays() {
        // Как у настоящей АКБ дома: малые потоки то в заряд (слабое солнце), то в разряд (ночью 20–40 Вт). По модулю за двое
        // суток это больше 1 кВт·ч, а нарастающий итог стоит на месте — заряд и не должен был измениться.
        steadyWorld().use { w ->
            idleBattery(w, w.wall - 2 * day, w.wall)
            batteryEnergy(w, w.wall - 2 * day) { i -> if (i % 2 == 0) 40.0 else -40.0 }
            w.start()
            w.mono += 1_000; w.process()
            assertEquals(w.plant.state!!.battery.soc.reason, 60.0, w.plant.state!!.battery.soc.live!!, 0.0)
        }
    }

    @Test fun steadyDriftOfBatteryEnergyMeansSocMustHaveChanged() {
        // Как дома на 29–30.11: от сети АКБ медленно отдаёт ≈ 36 Вт — за сутки 0,86 кВт·ч, это 6 % заряда.
        steadyWorld().use { w ->
            idleBattery(w, w.wall - 2 * day, w.wall)
            batteryEnergy(w, w.wall - 2 * day) { -36.0 }
            w.start()
            w.mono += 1_000; w.process()
            val soc = w.plant.state!!.battery.soc
            assertNull(soc.reason, soc.live)
            assertTrue(soc.reason, soc.reason.contains("энергия АКБ сдвинулась"))
        }
    }

    @Test fun hubDoesNotConfirmSocThatStoodThroughGridOutage() {
        steadyWorld().use { w ->
            idleBattery(w, w.wall - 2 * day, w.wall)
            val id = w.db.addEvent(w.namespace, w.wall - day, "grid_lost", 2, "Внешняя сеть пропала", "", "e1")
            w.db.closeEpisode(w.namespace, "e1", w.wall - day + hour)
            assertTrue(id > 0)
            w.start()
            w.mono += 1_000; w.process()
            val soc = w.plant.state!!.battery.soc
            assertNull(soc.reason, soc.live)
            assertTrue(soc.reason, soc.reason.contains("сети не было"))
        }
    }

    @Test fun statisticsKeepRecentMinutesWhenPeriodStartsBeforeThem() {
        DbWorld().use { w ->
            w.start()
            val slot = w.wallBase + minute
            w.db.write(w.namespace, emptyList(), emptyList(), listOf(
                EnergyStore.EnergyMinute(EnergyRecorder.E_PV, slot, 1.0, minute, w.wallBase, w.wallBase + day, "test")))
            var result: Pair<Map<String, Pair<Double, Long>>, Boolean>? = null
            w.hub.energyBetween("main", w.wallBase - minute * 2, slot + minute) { result = it }
            w.idle()
            assertEquals(1.0, result!!.first[EnergyRecorder.E_PV]?.first ?: 0.0, 1e-9)
        }
    }
}

/** EC-REV-004: переход на локальный адрес без разрыва — «Энергоцентр» узнаёт сервер только вместе со снимком этого соединения. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
@org.robolectric.annotation.LooperMode(org.robolectric.annotation.LooperMode.Mode.PAUSED)
class EnergyCenterReviewEndpointTest {
    private class Peer(private val name: String, private val snapshot: Boolean) : okhttp3.WebSocketListener() {
        @Volatile var gotSnapshotRequest = false
        @Volatile var answeredConfig = false
        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
            webSocket.send("""{"type":"auth_required"}""")
        }
        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
            val request = JSONObject(text)
            when (request.optString("type")) {
                "auth" -> webSocket.send("""{"type":"auth_ok"}""")
                "subscribe_events" -> response(webSocket, request.getInt("id"), JSONObject.NULL)
                "get_config" -> { response(webSocket, request.getInt("id"), JSONObject().put("location_name", name).put("time_zone", "UTC")); answeredConfig = true }
                "get_states" -> {
                    gotSnapshotRequest = true
                    if (snapshot) response(webSocket, request.getInt("id"), JSONArray().put(
                        JSONObject().put("entity_id", "sensor.soc").put("state", "50").put("attributes", JSONObject())))
                }
            }
        }
        private fun response(webSocket: okhttp3.WebSocket, id: Int, result: Any) {
            webSocket.send(JSONObject().put("id", id).put("type", "result").put("success", true).put("result", result).toString())
        }
        override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    private fun await(advance: Boolean = false, condition: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) {
            if (advance) shadowOf(Looper.getMainLooper()).idleFor(250, java.util.concurrent.TimeUnit.MILLISECONDS)
            else shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Условие не наступило", condition())
    }

    @Test fun promotedSocketWithoutOwnSnapshotDoesNotBindEnergyServer() {
        val local = okhttp3.mockwebserver.MockWebServer()
        val remote = okhttp3.mockwebserver.MockWebServer()
        val newPeer = Peer("new", false)
        val oldPeer = Peer("old", true)
        val model = MainViewModel()
        local.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(503))
        local.enqueue(okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(newPeer))
        remote.enqueue(okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(oldPeer))
        local.start(); remote.start()
        try {
            val config = EnergyConfig(roles = mapOf(EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc")))))
            model.energy.setConfigs(listOf(config))
            model.connectWebSocket(local.url("/").toString(), "synthetic-only",
                alternateHosts = listOf(remote.url("/").toString()), autoReconnect = true)
            model.subscribeEntities(listOf("sensor.soc"))
            await { model.uiState.value.haSession.synced && model.energy.instance != null }
            shadowOf(Looper.getMainLooper()).idleFor(5, java.util.concurrent.TimeUnit.MINUTES)
            await(advance = true) { newPeer.gotSnapshotRequest && newPeer.answeredConfig }
            repeat(8) { shadowOf(Looper.getMainLooper()).idleFor(250, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20) }
            // Новый сервер ответил get_config, но снимка своего соединения не прислал: прежний снимок — не его данные.
            assertNull(model.energy.instance)
        } finally {
            model.disconnectWebSocket()
            shadowOf(Looper.getMainLooper()).idle()
            local.shutdown(); remote.shutdown()
        }
    }
}
