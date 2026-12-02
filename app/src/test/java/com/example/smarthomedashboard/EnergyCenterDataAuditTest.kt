package com.example.smarthomedashboard

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.TimeZone
import java.util.concurrent.Executor

/**
 * Аудит 02.12.2026, путь данных «Энергоцентра»: каждый сценарий до исправления падал (кроме CSV — там падал сам тест
 * необработанным исключением фонового потока).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterDataAuditTest {
    private val minute = 60_000L
    private val hour = 60 * minute

    private class Inputs : EnergyInputs {
        override val timed get() = false
        override fun now() = System.currentTimeMillis()
        val states = mutableMapOf<String, String>()
        override val connected = true
        override val synced = true
        override fun state(id: String) = states[id]
        override fun attributes(id: String): JSONObject? = null
        override fun stale(id: String) = false
        override fun updatedAt(id: String): Long? = null
    }

    private class World(roles: Map<String, String>) : AutoCloseable {
        private val context = ApplicationProvider.getApplicationContext<Context>()
        var wall = 20 * 86_400_000L + 12 * 3_600_000L
        var mono = 1_000_000L
        val source = Inputs()
        val db = EnergyStore(context, null)
        val namespace = EnergyStore.system("A", "main")
        val hub = EnergyHub().apply {
            io = Executor { it.run() }
            clock = { mono }; wallClock = { wall }; inputs = { source }
            zone = TimeZone.getTimeZone("UTC")
        }
        val config = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 10.0)),
            roles = roles.map { (role, entity) -> role to EnergyConfig.Role(role, listOf(EnergyConfig.Source(entity))) }.toMap())
        init {
            PanelAlerts.enabled = false
            EnergyHub::class.java.getDeclaredField("store").apply { isAccessible = true }.set(hub, db)
            hub.attach(context)
        }
        val plant get() = hub.find("main")!!
        fun start() { hub.setInstance("A"); hub.setConfigs(listOf(config)); process() }
        fun process() { hub.process(plant); idle() }
        fun step(ms: Long = 10_000L) { mono += ms; wall += ms; process() }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        override fun close() { hub.setConfigs(emptyList()); hub.release(); db.close(); PanelAlerts.enabled = true }
    }

    @Test fun backfillAsksForGapEvenWhenLiveValueIsWrittenAtStart() {
        World(mapOf(EnergyRoles.PV_POWER to "sensor.pv")).use { w ->
            // Панель не работала два часа; при запуске солнце уже показывает живое значение — оно пишется в том же проходе.
            w.db.write(w.namespace, listOf(EnergyStore.Sample(EnergyRecorder.PV, w.wall - 2 * hour, 1_500.0)), emptyList(), emptyList())
            w.source.states["sensor.pv"] = "2000"
            val asked = ArrayList<JSONObject>()
            w.hub.reader = { _, payload, _ -> asked += payload }
            w.start()
            assertEquals("Пробел в два часа запрошен у HA", 1, asked.size)
            assertTrue(asked[0].optString("start_time").isNotBlank())
        }
    }

    @Test fun learnedCapacitySurvivesRestartInDatabase() {
        World(mapOf(EnergyRoles.BAT_SOC to "sensor.soc")).use { w ->
            val saved = JSONObject().put("nominal", 10.0).put("fp", w.config.batteryFingerprint()).put("learned", 9.4).put("windows", 3).toString()
            w.db.put(w.namespace, EnergyHub.KV_ESTIMATOR, saved)
            w.source.states["sensor.soc"] = "60"
            w.start()
            w.step()
            assertEquals("В памяти обучение восстановлено", 3, w.plant.estimator?.windows)
            val stored = JSONObject(w.db.get(w.namespace, EnergyHub.KV_ESTIMATOR)!!)
            assertEquals("В базе обучение не затёрто пустым", 3, stored.optInt("windows"))
        }
    }

    @Test fun outageOpenBeforeRestartIsNotDuplicated() {
        World(mapOf(EnergyRoles.GRID_VOLTAGE to "sensor.grid_v")).use { w ->
            w.db.addEvent(w.namespace, w.wall - hour, EnergyEvent.GRID_LOST.key, 2, "Внешняя сеть пропала", "", "grid:old")
            w.source.states["sensor.grid_v"] = "0"
            w.start()
            repeat(5) { w.step() }
            val open = w.db.events(w.namespace, 0, Long.MAX_VALUE, 50).filter { it.type == EnergyEvent.GRID_LOST.key }
            assertEquals("Одно отключение, начатое до перезапуска: ${open.map { it.episode }}", listOf("grid:old"), open.map { it.episode })
        }
    }

    @Test fun outageThatEndedWhilePanelWasOffIsClosed() {
        World(mapOf(EnergyRoles.GRID_VOLTAGE to "sensor.grid_v")).use { w ->
            w.db.addEvent(w.namespace, w.wall - hour, EnergyEvent.GRID_LOST.key, 2, "Внешняя сеть пропала", "", "grid:old")
            w.source.states["sensor.grid_v"] = "230"
            w.start()
            repeat(3) { w.step() }
            assertNull("Сеть уже есть — прежний эпизод закрыт", w.db.openEpisode(w.namespace, EnergyEvent.GRID_LOST.key))
        }
    }

    @Test fun singleZeroFromEnergyCounterIsNotCountedAsReset() {
        World(mapOf(EnergyRoles.GRID_IMPORT to "sensor.import")).use { w ->
            w.source.states["sensor.import"] = "4800"
            w.start()
            w.source.states["sensor.import"] = "0"; w.step()
            w.source.states["sensor.import"] = "4800.1"; w.step()
            assertEquals(0.1, w.plant.recorder.today(EnergyRecorder.E_IMPORT) ?: 0.0, 1e-6)
            // Настоящий сброс подтверждается следующим показанием: прибавки за сам сброс нет, дальше — от новой основы.
            w.source.states["sensor.import"] = "0.0"; w.step()
            w.source.states["sensor.import"] = "0.2"; w.step()
            w.source.states["sensor.import"] = "0.5"; w.step()
            assertEquals(0.4, w.plant.recorder.today(EnergyRecorder.E_IMPORT) ?: 0.0, 1e-6)
        }
    }

    @Test fun csvExportThatCannotWriteAnswersNullInsteadOfCrashing() {
        World(mapOf(EnergyRoles.PV_POWER to "sensor.pv")).use { w ->
            w.source.states["sensor.pv"] = "1000"
            w.start()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val notADir = File(context.cacheDir, "blocker").apply { writeText("x") }
            var answer: Int? = -1
            w.hub.exportCsv("main", w.wall - hour, w.wall, File(notADir, "energy.csv")) { answer = it }
            w.idle()
            assertNull(answer)
        }
    }
}
