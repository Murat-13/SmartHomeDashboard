package com.example.smarthomedashboard.deep

import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.smarthomedashboard.EnergyCenterCard
import com.example.smarthomedashboard.EnergyConfig
import com.example.smarthomedashboard.EnergyExpandedCard
import com.example.smarthomedashboard.MainActivity
import com.example.smarthomedashboard.data.TileEntity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Энергоцентр» сквозь всё приложение на эмуляторе (docs/energy-center.md): плитки трёх размеров читают виртуальные датчики
 * фальшивого Home Assistant, показания меняются событиями — день, облака, дождь, ночь, пропажа и возврат сети; затем
 * раскрытая карточка и пять вкладок. Шаги идут с паузами; для записи прогона с экрана их растягивает аргумент `pace` (секунды, по умолчанию 0,4).
 */
@RunWith(AndroidJUnit4::class)
class EnergyCenterDeepTest {
    private lateinit var ha: FakeHomeAssistant
    private var screen: TestScreen<MainActivity>? = null
    private val pace get() = argument("pace")?.toLongOrNull()?.times(1_000) ?: 400L

    @After fun stop() {
        screen?.close()
        if (::ha.isInitialized) ha.close()
    }

    private fun entity(role: String) = when (role) {
        "weather" -> "weather.virt_home"
        "sun" -> "sun.sun"
        else -> "sensor.virt_$role"
    }

    private fun unit(role: String) = when {
        role.endsWith("_power") -> "W"
        role.endsWith("_voltage") -> "V"
        role.endsWith("_frequency") -> "Hz"
        role.endsWith("_soc") -> "%"
        role.endsWith("_temperature") -> "°C"
        else -> null
    }

    private val day = mapOf(
        "grid_voltage" to "230", "grid_power" to "0", "grid_frequency" to "50.0",
        "pv_power" to "2840", "pv1_power" to "1440", "pv1_voltage" to "200", "pv2_power" to "1400", "pv2_voltage" to "199",
        "house_power" to "1620", "house_voltage" to "230", "house_frequency" to "50.0",
        "bat_power" to "1100", "bat_voltage" to "52.8", "bat_soc" to "78", "bat_temperature" to "24",
        "inv_mode" to "Solar", "inv_fault" to "0", "inv_warning" to "0", "inv_temperature" to "41",
        "weather" to "sunny", "sun" to "above_horizon")

    private val night = mapOf("weather" to "clear-night", "sun" to "below_horizon", "pv_power" to "0", "pv1_power" to "0", "pv2_power" to "0",
        "pv1_voltage" to "0", "pv2_voltage" to "0")
    private val noGrid = mapOf("grid_voltage" to "0", "grid_power" to "0", "grid_frequency" to "0")

    /** Шаги прогона: название и что изменилось относительно ясного дня. */
    private val steps = listOf(
        "Ясный день: солнце кормит дом и заряжает батарею" to emptyMap(),
        "Облака: солнце и сеть вместе" to mapOf("weather" to "cloudy", "grid_power" to "1200", "grid_voltage" to "229", "pv_power" to "1800",
            "pv1_power" to "900", "pv2_power" to "900", "house_power" to "2100", "bat_power" to "800", "bat_soc" to "52"),
        "Дождь: солнца почти нет, дом на сети" to mapOf("weather" to "rainy", "grid_power" to "1900", "pv_power" to "250", "pv1_power" to "130",
            "pv2_power" to "120", "house_power" to "2050", "bat_power" to "0", "bat_soc" to "52", "inv_mode" to "Line"),
        "Ночь: сеть кормит дом и заряжает батарею" to night + mapOf("grid_power" to "2100", "house_power" to "1000", "bat_power" to "1000",
            "bat_soc" to "42", "inv_mode" to "Line"),
        "Ночь, сети нет: дом на батарее" to night + noGrid + mapOf("house_power" to "1400", "bat_power" to "-1500", "bat_voltage" to "51.4",
            "bat_soc" to "40", "inv_mode" to "Battery"),
        "Батарея садится" to night + noGrid + mapOf("house_power" to "900", "bat_power" to "-950", "bat_voltage" to "49.2",
            "bat_soc" to "14", "inv_mode" to "Battery"),
        "Сеть вернулась" to night + mapOf("grid_power" to "3000", "house_power" to "900", "bat_power" to "2000", "bat_voltage" to "51.0",
            "bat_soc" to "15", "inv_mode" to "Line"),
        "Снег, датчик батареи недоступен" to mapOf("weather" to "snowy", "pv_power" to "600", "pv1_power" to "320", "pv2_power" to "280",
            "grid_power" to "1100", "house_power" to "1600", "bat_power" to "unavailable", "bat_soc" to "unavailable", "inv_mode" to "Line"),
        "Снова ясный день" to emptyMap())

    /** Что обязано быть на большой плитке после шага (не просто «что-то изменилось» — EC-AUD-038). */
    private val expected = listOf(
        listOf("СЕТЬ ЕСТЬ", "2,84 кВт", "1,62 кВт", "78%", "+1,10 кВт", "230 В"),
        listOf("СЕТЬ ЕСТЬ", "1,80 кВт", "2,10 кВт", "52%", "+800 Вт"),
        listOf("СЕТЬ ЕСТЬ", "250 Вт", "2,05 кВт", "52%"),
        listOf("СЕТЬ ЕСТЬ", "1,00 кВт", "42%", "+1,00 кВт"),
        listOf("СЕТИ НЕТ", "1,40 кВт", "40%", "−1,50 кВт"),
        listOf("СЕТИ НЕТ", "14%", "−950 Вт"),
        listOf("СЕТЬ ЕСТЬ", "15%", "+2,00 кВт"),
        listOf("СЕТЬ ЕСТЬ", "600 Вт", "1,60 кВт"),
        listOf("СЕТЬ ЕСТЬ", "2,84 кВт", "78%"))

    private fun send(values: Map<String, String>, push: Boolean) = values.forEach { (role, value) ->
        val attributes = JSONObject().apply { unit(role)?.let { put("unit_of_measurement", it) } }
        if (push) ha.push(entity(role), value, attributes) else ha.set(entity(role), value, attributes)
    }

    private fun labels(tile: View) = onMain { tile.findViewWithTag<EnergyCenterCard>("ec_compact").flow.labels.joinToString(" | ") { it.text } }

    @Test fun virtualSourcesWalkThrough() {
        assumeTrue("Только эмулятор: тест заменяет данные приложения", isEmulator())
        ha = FakeHomeAssistant()
        val base = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 15.0)), inverterModel = "11 кВт", ratedPowerW = 11_000.0)
        val config = base.copy(grid = base.grid.copy(returnConfirmSec = 2),
            roles = base.catalog().filter { it.id in day.keys }.associate { it.id to EnergyConfig.Role(it.id, listOf(EnergyConfig.Source(entity(it.id)))) })
        fun tile(id: String, x: Int, y: Int, w: Int, h: Int) = TileEntity(id, EnergyConfig.TYPE, "grid", "Энергоцентр", x, y, 1, 1,
            config = config.writeTo(EnergyConfig.newTileConfig(JSONObject().put("button_size", w).put("widget_height", h).toString())))
        send(day, push = false)
        prepareApp(ha, listOf(tile("ec_big", 30, 110, 1180, 680), tile("ec_mid", 1250, 110, 620, 350), tile("ec_tall", 1250, 490, 360, 620)))
        val opened = TestScreen(MainActivity::class.java).also { screen = it }
        val activity = opened.activity
        waitFor(30_000, "панель подключилась к фальшивому HA") { ha.connected() > 0 }
        val root = activity.window.decorView
        waitFor(30_000, "плитки на панели") { onMain { root.findViewWithTag<View>("ec_big") != null && root.findViewWithTag<View>("ec_tall") != null } }
        val big = onMain { root.findViewWithTag<View>("ec_big") }
        waitFor(20_000, "показания на плитке") { labels(big).isNotBlank() }

        var previous = ""
        steps.forEachIndexed { index, (title, change) ->
            send(day + change, push = true)
            SystemClock.sleep(pace * 7)
            // Хаб пересчитывает не чаще раза в секунду, а выдержка возврата сети считается от пересчёта: на медленном
            // эмуляторе CI ожидаемые подписи появляются позже фиксированной паузы. Ждём их до срока, проверки те же.
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < deadline && !expected[index].all { it in labels(big).split(" | ") }) SystemClock.sleep(200)
            val now = labels(big)
            log("Энергоцентр, шаг ${index + 1} «$title»: $now")
            assertTrue("На плитке нет подписей: $title", now.isNotBlank())
            expected[index].forEach { text -> assertTrue("Шаг «$title»: нет «$text» в $now", now.split(" | ").contains(text)) }
            assertTrue("Шаг «$title»: многоточие в $now", now.split(" | ").none { it.endsWith("…") })
            if (index in 1 until steps.lastIndex) assertNotEquals("Плитка не изменилась на шаге «$title»", previous, now)
            previous = now
        }
        assertEquals("К дому команд быть не должно", 0, ha.commands.size)

        // Раскрытая карточка: пять вкладок, пока она открыта — ещё одно изменение показаний.
        tap(activity, big)
        waitFor(15_000, "раскрытая карточка") { onMain { root.findViewWithTag<View>("ec_expanded") != null } }
        val expanded = onMain { root.findViewWithTag<EnergyExpandedCard>("ec_expanded") }
        SystemClock.sleep(pace * 5)
        send(day + steps[1].second, push = true)
        SystemClock.sleep(pace * 4)
        EnergyExpandedCard.Tab.entries.drop(1).forEach { tab ->
            val chip = onMain { expanded.findViewWithTag<View>("ec_x_tab_${tab.name.lowercase()}") }
            tap(activity, chip)
            SystemClock.sleep(pace * 5)
            assertTrue("Карточка закрылась на вкладке ${tab.title}", onMain { root.findViewWithTag<View>("ec_expanded") != null })
            log("Энергоцентр, вкладка «${tab.title}» открыта")
        }
        tap(activity, onMain { expanded.findViewWithTag<View>("ec_x_tab_overview") })
        SystemClock.sleep(pace * 3)
        tap(activity, onMain { expanded.findViewWithTag<View>("ec_x_close") })
        waitFor(15_000, "карточка свёрнута") { onMain { root.findViewWithTag<View>("ec_expanded") == null } }
        SystemClock.sleep(pace * 3)
        assertEquals("К дому команд быть не должно", 0, ha.commands.size)
        assertTrue("Главный поток не отвечает", mainThreadResponds(5_000))
    }
}
