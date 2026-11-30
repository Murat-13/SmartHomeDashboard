package com.example.smarthomedashboard.deep

import android.os.Debug
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.smarthomedashboard.EnergyConfig
import com.example.smarthomedashboard.MainActivity
import com.example.smarthomedashboard.data.TileEntity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/**
 * Нагрузка «Энергоцентра» на эмуляторе (аудит, этап G): та же панель и те же живые данные фальшивого HA (показания каждые
 * 2 с), без плиток «Энергоцентр» (`ecTiles=0`) и с тремя (`ecTiles=3`). Процессор процесса (/proc/self/stat), память (PSS,
 * Java), потоки — изнутри теста; кадры — `dumpsys gfxinfo` снаружи (сброс в начале окна, чтение в конце). Длительность
 * окна — аргумент `minutes` (по умолчанию 3). Итог — строки «EC_LOAD …» в журнале теста.
 */
@RunWith(AndroidJUnit4::class)
class EnergyCenterLoadDeepTest {
    private lateinit var ha: FakeHomeAssistant
    private var screen: TestScreen<MainActivity>? = null

    @After fun stop() {
        screen?.close()
        if (::ha.isInitialized) ha.close()
    }

    private val roles = mapOf("grid_voltage" to "V", "grid_power" to "W", "pv_power" to "W", "house_power" to "W", "bat_power" to "W",
        "bat_voltage" to "V", "bat_soc" to "%")

    private fun cpuTicks(): Long = File("/proc/self/stat").readText().substringAfterLast(')').trim().split(' ').let { it[11].toLong() + it[12].toLong() }
    private fun threads(): Int = File("/proc/self/status").readLines().first { it.startsWith("Threads:") }.substringAfter(':').trim().toInt()

    @Test fun panelLoadWithAndWithoutEnergyTiles() {
        assumeTrue("Только эмулятор: тест заменяет данные приложения", isEmulator())
        val tiles = argument("ecTiles")?.toIntOrNull() ?: 3
        val minutes = argument("minutes")?.toLongOrNull() ?: 3L
        ha = FakeHomeAssistant()
        val values = mutableMapOf("grid_voltage" to 230.0, "grid_power" to 300.0, "pv_power" to 2800.0, "house_power" to 1600.0,
            "bat_power" to 900.0, "bat_voltage" to 52.8, "bat_soc" to 70.0)
        fun publish(push: Boolean) = values.forEach { (role, v) ->
            val attrs = JSONObject().put("unit_of_measurement", roles[role])
            val text = if (role == "bat_soc") v.toInt().toString() else String.format(java.util.Locale.US, "%.1f", v)
            if (push) ha.push("sensor.load_$role", text, attrs) else ha.set("sensor.load_$role", text, attrs)
        }
        publish(false)
        val base = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 15.0)))
        val config = base.copy(roles = roles.keys.associateWith { EnergyConfig.Role(it, listOf(EnergyConfig.Source("sensor.load_$it"))) })
        fun tile(id: String, x: Int, y: Int, w: Int, h: Int) = TileEntity(id, EnergyConfig.TYPE, "grid", "Энергоцентр", x, y, 1, 1,
            config = config.writeTo(EnergyConfig.newTileConfig(JSONObject().put("button_size", w).put("widget_height", h).toString())))
        val all = listOf(tile("ec_big", 30, 110, 1180, 680), tile("ec_mid", 1250, 110, 620, 350), tile("ec_tall", 1250, 490, 360, 620))
        prepareApp(ha, all.take(tiles.coerceIn(0, 3)))
        val opened = TestScreen(MainActivity::class.java).also { screen = it }
        val root = opened.activity.window.decorView
        waitFor(30_000, "панель подключилась к фальшивому HA") { ha.connected() > 0 }
        if (tiles > 0) waitFor(30_000, "плитки на панели") { onMain { root.findViewWithTag<View>("ec_big") != null } }
        SystemClock.sleep(10_000)   // прогрев: первые кадры, JIT, подписки

        val random = Random(7)
        val pid = android.os.Process.myPid()
        log("EC_LOAD start tiles=$tiles pid=$pid minutes=$minutes")
        val ticksPerSecond = 100.0   // CLK_TCK на эмуляторах Android
        val startCpu = cpuTicks()
        val start = SystemClock.elapsedRealtime()
        var peakThreads = threads()
        val end = start + minutes * 60_000L
        while (SystemClock.elapsedRealtime() < end) {
            values["pv_power"] = (2800.0 + random.nextDouble(-300.0, 300.0))
            values["house_power"] = (1600.0 + random.nextDouble(-200.0, 200.0))
            values["bat_power"] = values["pv_power"]!! - values["house_power"]!! - values["grid_power"]!!.coerceAtMost(0.0)
            values["grid_voltage"] = 230.0 + random.nextDouble(-2.0, 2.0)
            publish(true)
            peakThreads = maxOf(peakThreads, threads())
            SystemClock.sleep(2_000)
        }
        val seconds = (SystemClock.elapsedRealtime() - start) / 1_000.0
        val cpu = (cpuTicks() - startCpu) / ticksPerSecond / seconds * 100
        val memory = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        log("EC_LOAD result tiles=$tiles seconds=${"%.0f".format(seconds)} cpu_percent_of_one_core=${"%.1f".format(cpu)} " +
            "pss_kb=${memory.totalPss} java_kb=${memory.getMemoryStat("summary.java-heap")} threads_end=${threads()} threads_peak=$peakThreads")
        log("EC_LOAD window_end tiles=$tiles")
        SystemClock.sleep(8_000)   // снаружи в это время снимается `dumpsys gfxinfo` за окно
        assertEquals("К дому команд быть не должно", 0, ha.commands.size)
        assertTrue("Главный поток не отвечает", mainThreadResponds(5_000))
    }
}
