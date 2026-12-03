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

    /** Размер снимка: альбомный по умолчанию, книжный — в [galleryPortrait]. */
    private var screenW = 1280
    private var screenH = 800
    private var suffix = ""

    private fun <T : Activity> shot(name: String, cls: Class<T>, tile: String? = null, extras: Intent.() -> Unit = {},
                                    after: (T) -> Unit = {}) {
        try {
            val intent = Intent(context, cls).apply { tile?.let { putExtra("tile_id", it) }; extras() }
            val controller = Robolectric.buildActivity(cls, intent)
            controller.get().setTheme(themeOf(cls))
            // Экрану на Compose нужно окно (иначе нет Recomposer).
            val created = controller.create().get()
            // PIN заранее «выключен» (как в GatesUiTest): иначе проверка PIN закрывает экран и касания галереи
            // (переключение разделов) пропускаются как по уходящему экрану.
            if (created is PinProtectedActivity) ReflectionHelpers.setField(created, "pinGateAccess", PinAccess(object : PinAccess.Storage {
                override fun read() = PinAccess.State(null, null)
                override fun write(state: PinAccess.State) = true
            }, object : PinAccess.Legacy { override fun read(): String? = null; override fun remove() = true },
                clock = object : PinAccess.Clock { override fun elapsed() = 0L; override fun boot() = "test" }, worker = {}))
            val activity = controller.start().resume().apply { if (cls == ArchiveActivity::class.java) visible() }.get()
            if (activity is PinProtectedActivity) {
                ReflectionHelpers.setField(activity, "pinAuthorized", true)
                ReflectionHelpers.setField(activity, "pinRequired", false)
            }
            activity.findViewById<View>(android.R.id.content).visibility = View.VISIBLE
            idle()
            after(activity)
            idle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()?.takeIf { it.isShowing && ownedBy(it, activity) }
            val root = dialog?.window?.decorView ?: activity.window.decorView
            val w = if (dialog != null) minOf(720, screenW - 80) else screenW; val h = if (dialog != null) 360 else screenH
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, if (dialog != null) View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY))
            val bh = root.measuredHeight
            root.layout(0, 0, w, bh)
            val bitmap = Bitmap.createBitmap(w, bh, Bitmap.Config.ARGB_8888)
            if (dialog != null) bitmap.eraseColor(0xFF0A1014.toInt())
            root.draw(Canvas(bitmap))
            val file = File("build/reports/gallery", "$name$suffix.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            println("GALLERY ok $name$suffix")
        } catch (t: Throwable) {
            println("GALLERY fail $name$suffix: $t")
        }
    }

    private fun ownedBy(dialog: android.app.Dialog, activity: Activity): Boolean {
        var c: android.content.Context? = dialog.context
        while (c is android.content.ContextWrapper) { if (c === activity) return true; c = c.baseContext }
        return false
    }

    private fun themeOf(cls: Class<*>): Int {
        val info = context.packageManager.getActivityInfo(android.content.ComponentName(context, cls), 0)
        return if (info.theme != 0) info.theme else context.applicationInfo.theme
    }

    @Test fun gallery() {
        org.junit.Assume.assumeTrue(System.getProperty("gallery") != null)
        all()
    }

    /** Те же экраны в книжной ориентации 800×1280, файлы с суффиксом -port. */
    @Test @Config(qualifiers = "ru-rRU-w800dp-h1280dp-port-mdpi") fun galleryPortrait() {
        org.junit.Assume.assumeTrue(System.getProperty("gallery") != null)
        screenW = 800; screenH = 1280; suffix = "-port"
        all()
    }

    private fun all() {
        shot("01-setup", SetupActivity::class.java)
        shot("02-ha-login", HaLoginActivity::class.java, extras = {
            putExtra(HaLoginActivity.EXTRA_LOCAL, "http://homeassistant.local:8123"); putExtra(HaLoginActivity.EXTRA_NAME, "Дом")
        })
        shot("03-camera-setup", CameraSetupActivity::class.java, extras = {
            putExtra(CameraSetupActivity.EXTRA_HOST, "camera.local"); putExtra(CameraSetupActivity.EXTRA_NAME, "Камера у ворот")
        })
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
        shot("09b-sensor-data", TileSettingsActivity::class.java, "sensor") { a ->
            a.findViewById<com.google.android.material.tabs.TabLayout>(R.id.editorTabs).let { t -> t.getTabAt(t.tabCount - 1)?.select() }
        }
        shot("28-row-dialog", BatteryModernEditorActivity::class.java, "bm") { a ->
            a.editRowDialog(a.draft.newRow(BatteryModernConfig.Section.entries.first()), isNew = true)
            // Экран в галерее может считаться закрывающимся (проверка PIN) — тогда показываем диалог сами.
            a.openRowDialog?.takeIf { !it.isShowing }?.show()
        }
        shot("29-pin-dialog", SettingsActivity::class.java) { a -> PinDialog(a, {}).show() }
        shot("30-side-drawer", MainActivity::class.java) { a ->
            (ReflectionHelpers.getField<Any?>(a, "drawer") as? SideDrawer)?.open()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        }
        shot("31-archive", ArchiveActivity::class.java, "db")
        shot("27-danger-dialog", TileSettingsActivity::class.java, "sensor") { a ->
            ModernUi.dangerDialog(a, "Удалить плитку «Кухня»?", "Соседние плитки не изменятся.", "Удалить") {}.show()
        }
    }
}
