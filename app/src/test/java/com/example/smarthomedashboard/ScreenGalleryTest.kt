package com.example.smarthomedashboard

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import com.example.smarthomedashboard.data.TileEntity
import com.example.smarthomedashboard.data.TileManager
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

/**
 * Галерея экранов меню для просмотра дизайна «Сумерки» (docs/design-dusk.md): каждый экран рисуется в
 * build/reports/gallery. Только по запросу: `./gradlew testDebugUnitTest --tests '*ScreenGalleryTest*' -Pgallery=1`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "ru-rRU-w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ScreenGalleryTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before fun seed() {
        context.getSharedPreferences("tiles_prefs", 0).edit().clear().commit()
        TileEditorPreviewSource.attach(MainViewModel())
        TileManager(context).saveTiles(listOf(
            TileEntity("sensor", "sensor", "grid", "Кухня", 10, 20, 1, 1),
            TileEntity("group", "group", "grid", "Свет навес", 10, 200, 1, 1,
                config = """{"entity_ids":["switch.naves_1","switch.naves_2","light.naves_3"],"child_names":["Левый","Центр","Правый"]}"""),
            TileEntity("btn", "button", "grid", "Свет в кухне", 10, 380, 1, 1, config = """{"entity_id":"light.kitchen"}"""),
            TileEntity("bm", BatteryModernConfig.TYPE, "grid", "АКБ", 300, 20, 1, 1, config = BatteryModernConfig.newTileConfig()),
            TileEntity("pm", PowerModernConfig.TYPE, "grid", "Сеть", 600, 20, 1, 1, config = PowerModernConfig.newTileConfig("grid")),
            TileEntity("hc", HomeClimateConfig.TYPE, "grid", "Климат", 300, 300, 1, 1, config = HomeClimateConfig.newTileConfig()),
            TileEntity("inv", InverterModernConfig.TYPE, "grid", "Инвертор", 600, 300, 1, 1, config = InverterModernConfig.newTileConfig()),
            TileEntity("ec", EnergyConfig.TYPE, "grid", "Энергоцентр", 900, 20, 1, 1, config = EnergyConfig.newTileConfig()),
            TileEntity("db", DoorbellConfig.TYPE, "grid", "Домофон", 900, 300, 1, 1, config = DoorbellConfig.newTileConfig()),
            TileEntity("gt", GateTileConfig.TYPE, "grid", "Калитка", 10, 500, 1, 1, config = GateTileConfig.newTileConfig()),
        ))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun <T : Activity> shot(name: String, cls: Class<T>, tile: String? = null, after: (T) -> Unit = {}) {
        try {
            val intent = Intent(context, cls).apply { tile?.let { putExtra("tile_id", it) } }
            val controller = Robolectric.buildActivity(cls, intent)
            controller.get().setTheme(themeOf(cls))
            val activity = controller.create().start().resume().get()
            if (activity is PinProtectedActivity) {
                ReflectionHelpers.setField(activity, "pinAuthorized", true)
                ReflectionHelpers.setField(activity, "pinRequired", false)
            }
            activity.findViewById<View>(android.R.id.content).visibility = View.VISIBLE
            idle()
            after(activity)
            idle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            val root = dialog?.window?.decorView ?: activity.window.decorView
            val w = if (dialog != null) 720 else 1280; val h = if (dialog != null) 360 else 800
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, if (dialog != null) View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY))
            val bh = root.measuredHeight
            root.layout(0, 0, w, bh)
            val bitmap = Bitmap.createBitmap(w, bh, Bitmap.Config.ARGB_8888)
            if (dialog != null) bitmap.eraseColor(0xFF0A1014.toInt())
            root.draw(Canvas(bitmap))
            val file = File("build/reports/gallery", "$name.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            println("GALLERY ok $name")
        } catch (t: Throwable) {
            println("GALLERY fail $name: $t")
        }
    }

    private fun themeOf(cls: Class<*>): Int {
        val info = context.packageManager.getActivityInfo(android.content.ComponentName(context, cls), 0)
        return if (info.theme != 0) info.theme else context.applicationInfo.theme
    }

    @Test fun gallery() {
        org.junit.Assume.assumeTrue(System.getProperty("gallery") != null)
        shot("01-setup", SetupActivity::class.java)
        shot("02-ha-login", HaLoginActivity::class.java)
        shot("03-camera-setup", CameraSetupActivity::class.java)
        shot("04-copy-out", CopyOutActivity::class.java)
        shot("05-copy-in", CopyInActivity::class.java)
        shot("06-settings", SettingsActivity::class.java)
        shot("07-voice-alerts", VoiceAlertsActivity::class.java)
        shot("08-sensor-picker", SensorPickerActivity::class.java)
        shot("09-tile-settings", TileSettingsActivity::class.java, "sensor")
        shot("10-advanced", AdvancedWidgetSettingsActivity::class.java, "sensor")
        shot("11-child-buttons", ChildButtonsEditorActivity::class.java, "group")
        shot("12-battery-editor", BatteryModernEditorActivity::class.java, "bm")
        shot("13-power-editor", PowerModernEditorActivity::class.java, "pm")
        shot("14-climate-editor", HomeClimateEditorActivity::class.java, "hc")
        shot("15-inverter-editor", InverterModernEditorActivity::class.java, "inv")
        shot("16-energy-editor", EnergyCenterEditorActivity::class.java, "ec")
        shot("17-doorbell-editor", DoorbellEditorActivity::class.java, "db")
        shot("18-gates", GatesActivity::class.java)
        shot("19-tablet", TabletActivity::class.java)
        shot("20-support", SupportActivity::class.java)
        shot("21-safe-start", SafeStartActivity::class.java)
        shot("22-gate-editor", GateEditorActivity::class.java)
        shot("23-gate-tile-editor", GateTileEditorActivity::class.java, "gt")
        shot("24-main", MainActivity::class.java)
        for (key in listOf("screen", "backups", "security", "about")) shot("06-settings-$key", SettingsActivity::class.java) { a ->
            a.findViewById<android.widget.LinearLayout>(R.id.settingsNav).getChildAt(SettingsHub.pages.indexOfFirst { it.key == key }).performClick()
        }
        shot("25-button-look", TileSettingsActivity::class.java, "btn") { a ->
            a.findViewById<com.google.android.material.tabs.TabLayout>(R.id.editorTabs).let { t -> t.getTabAt(1)?.select() }
        }
        shot("26-leave-dialog", ChildButtonsEditorActivity::class.java, "group") { a ->
            ModernUi.leaveDialog(a, "Устройства или имена кнопок группы изменены.", {}, {}).show()
        }
        shot("27-danger-dialog", TileSettingsActivity::class.java, "sensor") { a ->
            ModernUi.dangerDialog(a, "Удалить плитку «Кухня»?", "Соседние плитки не изменятся.", "Удалить") {}.show()
        }
    }
}
