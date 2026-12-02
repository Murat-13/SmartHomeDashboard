package com.example.smarthomedashboard

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.example.smarthomedashboard.data.TileEntity
import com.example.smarthomedashboard.data.TileManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Галерея главной панели «Сумерки» (этап 3, docs/design-dusk.md): все типы плиток без наложений, в нескольких
 * состояниях (покой, включено и заряд, авария, нет данных) и раскрытые карточки. Только для просмотра, без
 * проверок вида: `./gradlew testDebugUnitTest --tests '*PanelGalleryTest*' -Pgallery=1` → build/reports/gallery/panel-*.png.
 * Данные HA — выдуманные, команды никуда не уходят.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], shadows = [PanelSessionResources::class], qualifiers = "ru-rRU-w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class PanelGalleryTest {
    private val activity by lazy { Robolectric.buildActivity(MainActivity::class.java).get().apply { pinGestureFixture(this) } }
    private val panel by lazy { FrameLayout(activity) }
    private val viewModel get() = MainActivity::class.java.getDeclaredMethod("getViewModel")
        .apply { isAccessible = true }.invoke(activity) as MainViewModel
    private val controller get() = MainActivity::class.java.getDeclaredMethod("getPanelController")
        .apply { isAccessible = true }.invoke(activity) as DashboardPanelController
    private val state get() = ReflectionHelpers.getField<MutableStateFlow<MainUiState>>(viewModel, "_uiState")
    private var width = 1280
    private var height = 800

    @After fun cleanup() { PinSecurityUi.session.revoke() }

    private fun size(w: Int, h: Int) = """{"button_size":$w,"widget_height":$h}"""

    private fun battery(): String {
        var c = BatteryModernConfig()
        mapOf(BatteryModernConfig.ROLE_SOC to "sensor.bat_soc", BatteryModernConfig.ROLE_POWER to "sensor.bat_p",
            BatteryModernConfig.ROLE_VOLTAGE to "sensor.bat_v", BatteryModernConfig.ROLE_TEMPERATURE to "sensor.bat_t",
            BatteryModernConfig.ROLE_RUNTIME to "sensor.bat_rt").forEach { (role, id) ->
            c.row(role)?.let { c = c.withRow(it.copy(entityId = id)) }
        }
        return c.writeTo(size(440, 290))
    }

    private fun power(profile: String, prefix: String, w: Int, h: Int): String {
        var c = PowerModernConfig.profile(profile)
        c = c.withRow(c.row("voltage")!!.copy(entityId = "sensor.${prefix}_v"))
            .withRow(c.row("power")!!.copy(entityId = "sensor.${prefix}_p"))
            .withRow(c.row("frequency")!!.copy(entityId = "sensor.${prefix}_f"))
        return c.writeTo(size(w, h))
    }

    private fun inverter(): String {
        var c = InverterModernConfig()
        listOf(InverterModernConfig.ROLE_PV_POWER, InverterModernConfig.ROLE_GRID_POWER, InverterModernConfig.ROLE_BATTERY_POWER,
            InverterModernConfig.ROLE_LOAD_POWER, InverterModernConfig.ROLE_BATTERY_SOC, InverterModernConfig.ROLE_FAULT,
            InverterModernConfig.ROLE_GRID_VOLTAGE, InverterModernConfig.ROLE_MODE).forEach { role ->
            c.row(role)?.let { c = c.withRow(it.copy(entityId = "sensor.inv_$role")) }
        }
        return c.writeTo(InverterModernConfig.newTileConfig(size(230, 290)))
    }

    private fun climate(): String {
        val rooms = listOf(
            HomeClimateConfig.Room("r1", "Гостиная", "sofa", "sensor.t1", "sensor.h1"),
            HomeClimateConfig.Room("r2", "Спальня", "bed", "sensor.t2", "sensor.h2"),
            HomeClimateConfig.Room("r3", "Детская", null, "sensor.t3", "sensor.h3"))
        return HomeClimateConfig(weather = HomeClimateConfig.Weather(entityId = "weather.home"), rooms = rooms,
            favorites = listOf("r1", "r2")).writeTo(HomeClimateConfig.newTileConfig(size(320, 290)))
    }

    private fun energy(scenario: String): String {
        val c = EnergyConfig.from(EnergyConfig.newTileConfig(size(460, 262)))
        return c.copy(demo = EnergyConfig.Demo(true, scenario)).writeTo(EnergyConfig.newTileConfig(size(460, 262)))
    }

    private fun tiles(energyScenario: String) = listOf(
        TileEntity("grid", PowerModernConfig.TYPE, "grid", "Сеть · Вход", 16, 16, 1, 1,
            config = power(PowerModernConfig.PROFILE_GRID, "grid", 230, 290)),
        TileEntity("inv", InverterModernConfig.TYPE, "grid", "Инвертор", 258, 16, 1, 1, config = inverter()),
        TileEntity("bm", BatteryModernConfig.TYPE, "grid", "АКБ", 500, 16, 1, 1, config = battery()),
        TileEntity("hc", HomeClimateConfig.TYPE, "grid", "Климат", 952, 16, 1, 1, config = climate()),
        TileEntity("ec", EnergyConfig.TYPE, "grid", "Энергоцентр", 16, 316, 1, 1, config = energy(energyScenario)),
        TileEntity("db", DoorbellConfig.TYPE, "grid", "Домофон", 488, 316, 1, 1,
            config = DoorbellConfig.newTileConfig(size(340, 262))),
        TileEntity("out", PowerModernConfig.TYPE, "grid", "Инвертор · Выход", 840, 316, 1, 1,
            config = power(PowerModernConfig.PROFILE_INVERTER, "out", 200, 262)),
        TileEntity("gt", GateTileConfig.TYPE, "grid", "Калитка", 1056, 316, 1, 1,
            config = GateTileConfig.newTileConfig(size(208, 120))),
        TileEntity("clock", "clock", "grid", "Часы", 1056, 456, 1, 1, config = size(208, 128)),
        TileEntity("light", "button", "bottom_panel", "Свет в кухне", 16, 600, 1, 1,
            config = """{"entity_id":"light.kitchen","button_size":130,"button_style":"modern"}"""),
        TileEntity("boiler", "button", "bottom_panel", "Бойлер", 168, 600, 1, 1,
            config = """{"entity_id":"switch.boiler","button_size":130,"button_style":"modern"}"""),
        TileEntity("naves", "group", "bottom_panel", "Свет навес", 320, 600, 1, 1,
            config = """{"entity_ids":["switch.naves_1","switch.naves_2","light.naves_3"],"child_names":["Левый","Центр","Правый"],"button_size":130,"button_style":"modern"}"""),
        TileEntity("pump", "button", "bottom_panel", "Насос", 472, 600, 1, 1,
            config = """{"entity_id":"switch.pump","button_size":130,"button_style":"classic"}"""),
        TileEntity("porch", "group", "bottom_panel", "Крыльцо", 624, 600, 1, 1,
            config = """{"entity_ids":["light.porch_1","light.porch_2"],"child_names":["Над дверью","Ступени"],"button_size":130,"button_style":"classic"}"""),
        TileEntity("out_t", "sensor", "grid", "На улице", 776, 600, 1, 1,
            config = """{"entity_ids":["sensor.out_t"],"button_size":220,"widget_height":130}"""),
        TileEntity("soc", "battery", "grid", "АКБ дачи", 1012, 600, 1, 1,
            config = """{"entity_id":"sensor.soc2","button_size":252,"widget_height":130}"""),
    )

    private val rest = mapOf(
        "sensor.grid_v" to "228", "sensor.grid_p" to "412", "sensor.grid_f" to "50.0",
        "sensor.out_v" to "230", "sensor.out_p" to "395", "sensor.out_f" to "50.0",
        "sensor.bat_soc" to "64", "sensor.bat_p" to "-8", "sensor.bat_v" to "52.6", "sensor.bat_t" to "21", "sensor.bat_rt" to "16.9",
        "sensor.inv_pv_power" to "0", "sensor.inv_grid_power" to "412", "sensor.inv_battery_power" to "0", "sensor.inv_load_power" to "395",
        "sensor.inv_battery_soc" to "64", "sensor.inv_fault" to "0", "sensor.inv_grid_voltage" to "228", "sensor.inv_mode" to "Line",
        "weather.home" to "cloudy", "sensor.t1" to "22.4", "sensor.h1" to "41", "sensor.t2" to "20.1", "sensor.h2" to "45",
        "sensor.t3" to "21.3", "sensor.h3" to "43",
        "light.kitchen" to "off", "switch.boiler" to "off", "switch.pump" to "off",
        "switch.naves_1" to "off", "switch.naves_2" to "off", "light.naves_3" to "off",
        "light.porch_1" to "off", "light.porch_2" to "off", "sensor.out_t" to "-3.5", "sensor.soc2" to "71",
    )
    private val active = rest + mapOf(
        "light.kitchen" to "on", "switch.boiler" to "on", "switch.naves_1" to "on", "light.naves_3" to "on",
        "switch.pump" to "on", "light.porch_1" to "on",
        "sensor.bat_p" to "860", "sensor.inv_pv_power" to "2840", "sensor.inv_battery_power" to "860", "sensor.inv_grid_power" to "0",
        "sensor.inv_load_power" to "1980", "sensor.inv_mode" to "Battery",
    )
    private val alarm = rest + mapOf(
        "sensor.grid_v" to "0", "sensor.grid_p" to "0", "sensor.grid_f" to "0",
        "sensor.out_v" to "247", "sensor.bat_soc" to "8", "sensor.bat_p" to "-1240", "sensor.bat_rt" to "0.6",
        "sensor.inv_grid_power" to "0", "sensor.inv_grid_voltage" to "0", "sensor.inv_battery_power" to "-1240",
        "sensor.inv_battery_soc" to "8", "sensor.inv_fault" to "1", "sensor.inv_mode" to "Fault", "sensor.soc2" to "15",
        "light.kitchen" to "unavailable",
    )

    private fun attributes(id: String) = when {
        id.endsWith("_soc") || id.startsWith("sensor.h") || id == "sensor.soc2" -> JSONObject().put("unit_of_measurement", "%")
        id.endsWith("_p") || id.endsWith("power") -> JSONObject().put("unit_of_measurement", "W")
        id.endsWith("_v") || id.endsWith("voltage") -> JSONObject().put("unit_of_measurement", "V")
        id.endsWith("_f") -> JSONObject().put("unit_of_measurement", "Hz")
        id.startsWith("sensor.t") || id == "sensor.bat_t" || id == "sensor.out_t" -> JSONObject().put("unit_of_measurement", "°C")
        id == "sensor.bat_rt" -> JSONObject().put("unit_of_measurement", "h")
        id == "weather.home" -> JSONObject().put("temperature", -3.5).put("humidity", 86).put("wind_speed", 4.2)
            .put("pressure", 1012).put("temperature_unit", "°C")
        else -> JSONObject()
    }

    private fun open(values: Map<String, String>?, energyScenario: String, hour: Int) {
        activity.setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        activity.resources.displayMetrics.widthPixels = width
        activity.resources.displayMetrics.heightPixels = height
        TileManager(activity).saveTiles(tiles(energyScenario))
        ReflectionHelpers.setField(activity, "tileManager", TileManager(activity))
        ReflectionHelpers.setField(activity, "bottomPanel", panel)
        ReflectionHelpers.setField(activity, "dimOverlay", View(activity).apply { visibility = View.GONE })
        ReflectionHelpers.setField(activity, "yandexWeatherManager", YandexWeatherManager(activity))
        val backdrop = ModernBackdrop(activity)
        ModernBackdrop.TimeOfDay.apply(backdrop, Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0) })
        val root = FrameLayout(activity).apply { background = backdrop }
        root.addView(panel)
        activity.window.setContentView(root)
        ReflectionHelpers.setField(activity.delegate, "mSubDecorInstalled", true)
        ReflectionHelpers.setField(activity.delegate, "mWindow", activity.window)
        // Окно подключено к WindowManager: View получают onAttachedToWindow и выполняют отложенные post (подгонка цифр).
        activity.windowManager.addView(activity.window.decorView, activity.window.attributes)
        if (values != null) {
            state.value = state.value.copy(haSession = HaSession(connected = true))
            viewModel.onStatesSnapshot(values.map { (id, v) -> HaEntityState(id, v, attributes(id)) })
            state.value = state.value.copy(haSession = HaSession(connected = true, synced = true))
        }
        controller.refreshBottomPanel()
        advance(600)
    }

    private fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(16L, left)
            shadowOf(Looper.getMainLooper()).idleFor(step, TimeUnit.MILLISECONDS)
            left -= step
        }
    }

    private fun tap(view: View) {
        val time = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEachIndexed { i, action ->
            val e = MotionEvent.obtain(time, time + i, action, 20f, 20f, 0)
            try { view.dispatchTouchEvent(e) } finally { e.recycle() }
        }
    }

    private fun shot(name: String) {
        val root = activity.window.decorView
        repeat(4) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            advance(700)
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF0D0F11.toInt())
        root.draw(Canvas(bitmap))
        val file = File("build/reports/gallery/panel-$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        println("GALLERY ok panel-$name")
    }

    private fun expanded(name: String, tileId: String) {
        try {
            shot("$name-before")
            File("build/reports/gallery/panel-$name-before.png").delete()
            tap(panel.findViewWithTag(tileId))
            advance(700)
            shot(name)
        } catch (t: Throwable) {
            println("GALLERY fail panel-$name: $t")
        }
    }

    private fun gallery() = assumeTrue(System.getProperty("gallery") != null)

    @Test fun rest() { gallery(); open(rest, "V08", 13); shot("rest") }
    @Test fun active() { gallery(); open(active, "V01", 20); shot("active") }
    @Test fun alarm() { gallery(); open(alarm, "V05", 23); shot("alarm") }
    @Test fun unavailable() { gallery(); open(null, "V01", 13); shot("unavailable") }

    @Config(qualifiers = "ru-rRU-w800dp-h1280dp-port-mdpi")
    @Test fun restPortrait() { gallery(); width = 800; height = 1280; open(rest, "V08", 13); shot("rest-port") }
    @Config(qualifiers = "ru-rRU-w800dp-h1280dp-port-mdpi")
    @Test fun activePortrait() { gallery(); width = 800; height = 1280; open(active, "V01", 20); shot("active-port") }

    @Test fun expandedBattery() { gallery(); open(active, "V01", 13); expanded("x-battery", "bm") }
    @Test fun expandedPower() { gallery(); open(rest, "V01", 13); expanded("x-power", "grid") }
    @Test fun expandedPowerAlarm() { gallery(); open(alarm, "V05", 13); expanded("x-power-alarm", "grid") }
    @Test fun expandedClimate() { gallery(); open(rest, "V01", 13); expanded("x-climate", "hc") }
    @Test fun expandedInverter() { gallery(); open(active, "V01", 13); expanded("x-inverter", "inv") }
    @Test fun expandedEnergy() { gallery(); open(active, "V01", 13); expanded("x-energy", "ec") }
    @Test fun expandedDoorbell() { gallery(); open(rest, "V01", 13); expanded("x-doorbell", "db") }
    @Test fun expandedSensor() { gallery(); open(rest, "V01", 13); expanded("x-sensor", "out_t") }
    // Окно звонка рисует DoorbellVisualTest (build/reports/doorbell/ring_window*.png).
    @Test fun groupPanel() {
        gallery(); open(active, "V01", 13)
        try {
            val view = panel.findViewWithTag<View>("naves")
            val time = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 20f, 20f, 0)
            view.dispatchTouchEvent(down); down.recycle()
            advance(1200)
            val up = MotionEvent.obtain(time, time + 1200, MotionEvent.ACTION_UP, 20f, 20f, 0)
            view.dispatchTouchEvent(up); up.recycle()
            advance(700)
            shot("x-group")
        } catch (t: Throwable) { println("GALLERY fail panel-x-group: $t") }
    }
}
