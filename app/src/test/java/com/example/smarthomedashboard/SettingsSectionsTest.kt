package com.example.smarthomedashboard

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.lang.reflect.InvocationTargetException

// Пять разделов, немедленное применение безопасных параметров и защита адреса HA до проверки.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "ru-rRU-w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsSectionsTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("dashboard_prefs", 0)
    private val controller = Robolectric.buildActivity(SettingsActivity::class.java)
    private val activity by lazy {
        prefs.edit().clear().putString("ha_local_host", "http://previous.example.invalid")
            .putInt("screen_timeout_minutes", 5).putInt("pin_session_minutes", 60).commit()
        controller.create().get().also {
            allowSettingsTestAccess(it)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun nav() = activity.findViewById<LinearLayout>(R.id.settingsNav)
    private fun visible(id: Int) = activity.findViewById<View>(id).visibility == View.VISIBLE
    private fun invoke(name: String) = try {
        SettingsActivity::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(activity)
    } catch (e: InvocationTargetException) { throw e.targetException }

    /** Пункт общего меню настроек (docs/design-dusk.md) по ключу раздела. */
    private fun navItem(key: String) = nav().getChildAt(SettingsHub.pages.indexOfFirst { it.key == key })

    @Test fun navigationShowsOneSectionInAgreedOrder() {
        // «Сумерки» (решение владельца 02.12.2026): все разделы одним списком, отдельные экраны — тоже в нём.
        assertEquals(listOf("Соединения", "Экран", "Звук и голос", "Калитки и ворота", "Планшет", "Копии и перенос",
            "Безопасность", "Сбои и отчёт", "О приложении"),
            (0 until nav().childCount).map { (nav().getChildAt(it) as TextView).text.toString() })
        assertTrue(visible(R.id.sectionConnections))
        assertTrue(navItem("connections").isSelected)
        navItem("backups").performClick()
        assertTrue(visible(R.id.sectionDevice))
        listOf(R.id.sectionConnections, R.id.sectionScreen, R.id.sectionSecurity, R.id.sectionAbout).forEach { assertFalse(visible(it)) }
        assertTrue(navItem("backups").isSelected)
        assertFalse(navItem("connections").isSelected)
        // Возврат в раздел, открытый при входе (раньше нажатие на него игнорировалось).
        navItem("screen").performClick()
        assertTrue(visible(R.id.sectionScreen))
        navItem("connections").performClick()
        assertTrue(visible(R.id.sectionConnections))
        assertFalse(visible(R.id.sectionScreen))
        assertTrue(navItem("connections").isSelected)
        // Отдельный экран открывается из того же меню одним касанием.
        navItem("gates").performClick()
        assertEquals(GatesActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
    }

    @Test fun signInAgainUsesAddressesFromFieldsAndShowsSavedOnesAfterwards() {
        activity.findViewById<EditText>(R.id.etHaLocalHost).setText("   ")
        activity.findViewById<View>(R.id.btnHaLogin).performClick()
        assertEquals("Укажите локальный или внешний адрес Home Assistant", activity.findViewById<TextView>(R.id.tvHaConnectionStatus).text.toString())
        activity.findViewById<EditText>(R.id.etHaLocalHost).setText("http://192.168.77.10:8123")
        activity.findViewById<EditText>(R.id.etHaRemoteHost).setText("https://home.example.com")
        activity.findViewById<View>(R.id.btnHaLogin).performClick()
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(HaLoginActivity::class.java.name, started.intent.component!!.className)
        assertEquals("http://192.168.77.10:8123", started.intent.getStringExtra(HaLoginActivity.EXTRA_LOCAL))
        assertEquals("https://home.example.com", started.intent.getStringExtra(HaLoginActivity.EXTRA_EXTERNAL))
        // До успешного входа ничего не сохранено; отмена оставляет прежнее.
        assertEquals("http://previous.example.invalid", prefs.getString("ha_local_host", null))
        shadowOf(activity).receiveResult(started.intent, android.app.Activity.RESULT_CANCELED, null)
        assertEquals("http://192.168.77.10:8123", activity.findViewById<EditText>(R.id.etHaLocalHost).text.toString())
        prefs.edit().putString("ha_local_host", "http://192.168.77.10:8123").putString("ha_remote_host", "").commit() // как HaConnector
        activity.findViewById<View>(R.id.btnHaLogin).performClick()
        shadowOf(activity).receiveResult(shadowOf(activity).nextStartedActivityForResult.intent, android.app.Activity.RESULT_OK, null)
        assertEquals("", activity.findViewById<EditText>(R.id.etHaRemoteHost).text.toString())
        assertFalse("сохранять больше нечего", ArchitectureTestAccess.methods(activity).single { it.name == "haChanged" }
            .apply { isAccessible = true }.invoke(activity) as Boolean)
    }

    @Test fun findInNetworkOnlyFillsTheField() {
        var change: ((List<HaFound>) -> Unit)? = null
        activity.newDiscovery = { context, on -> change = on; HaDiscovery(context, on, object : HaBrowser {
            override fun start(onService: (HaService) -> Unit) {}
            override fun stop() {}
        }, names = emptyList(), network = { null }) }
        activity.findViewById<View>(R.id.btnHaFind).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        change!!(listOf(HaFound("http://192.168.77.10:8123", "Мой дом", "2026.11.3", "u1", "https://home.example.com")))
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        shadowOf(dialog.listView).performItemClick(0)
        assertEquals("http://192.168.77.10:8123", activity.findViewById<EditText>(R.id.etHaLocalHost).text.toString())
        assertEquals("https://home.example.com", activity.findViewById<EditText>(R.id.etHaRemoteHost).text.toString())
        assertEquals("сохраняется только проверкой или входом", "http://previous.example.invalid", prefs.getString("ha_local_host", null))
    }

    /** Аудит 25.11.2026, STAB-06: экран закрылся сам (возврат на панель) с открытым поиском — поиск останавливается, а не идёт до перезапуска. */
    @Test fun searchStopsWithTheScreen() {
        var running = 0
        activity.newDiscovery = { context, on -> HaDiscovery(context, on, object : HaBrowser {
            override fun start(onService: (HaService) -> Unit) { running++ }
            override fun stop() { running-- }
        }, names = emptyList(), network = { null }) }
        activity.findViewById<View>(R.id.btnHaFind).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, running)
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog() as android.app.AlertDialog
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("поиск остановлен", 0, running)
        assertFalse("окно не осталось без экрана", dialog.isShowing)
    }

    @Test fun safeSettingsApplyImmediatelyAndInvalidValuesAreNotWritten() {
        activity.findViewById<EditText>(R.id.etScreenTimeout).setText("7")
        assertEquals(7, prefs.getInt("screen_timeout_minutes", 0))
        activity.findViewById<EditText>(R.id.etScreenTimeout).setText("0")
        assertEquals(7, prefs.getInt("screen_timeout_minutes", 0))
        activity.findViewById<EditText>(R.id.etPinSessionMinutes).setText("0")
        assertEquals(60, prefs.getInt("pin_session_minutes", 0))
        activity.findViewById<EditText>(R.id.etPinSessionMinutes).setText("1001")
        assertEquals(60, prefs.getInt("pin_session_minutes", 0))
        activity.findViewById<EditText>(R.id.etPinSessionMinutes).setText("1")
        assertEquals(1, prefs.getInt("pin_session_minutes", 0))
        activity.findViewById<EditText>(R.id.etPinSessionMinutes).setText("45")
        assertEquals(45, prefs.getInt("pin_session_minutes", 0))
        activity.findViewById<CompoundButton>(R.id.rbFahrenheit).isChecked = true
        assertEquals("F", prefs.getString("temp_unit", null))
        val haptics = activity.findViewById<CompoundButton>(R.id.cbModernHaptics)
        haptics.isChecked = !haptics.isChecked
        assertEquals(haptics.isChecked, prefs.getBoolean(ModernHaptics.PREF, !haptics.isChecked))
        val motion = activity.findViewById<CompoundButton>(R.id.cbMotionEnabled)
        assertTrue(motion.isChecked) // по умолчанию — как раньше
        motion.isChecked = false
        assertFalse(prefs.getBoolean(MainActivity.PREF_MOTION_ENABLED, true))
        // Адрес HA так не применяется: только через проверку.
        activity.findViewById<EditText>(R.id.etHaLocalHost).setText("http://other.example.invalid")
        assertEquals("http://previous.example.invalid", prefs.getString("ha_local_host", null))
    }

    @Test fun changedAddressIsNotSavedBeforeSuccessfulProbe() {
        // Чтение токена ждёт сигнала теста: раньше быстрый отказ чтения мог завершить проверку синхронно
        // внутри saveConnections (withContext(IO) без приостановки), и кнопка уже снова была включена.
        val tokenRead = java.util.concurrent.CountDownLatch(1)
        org.robolectric.util.ReflectionHelpers.setField(activity, "haTokens", haTokenTestAccess(activity, tokenRead))
        activity.findViewById<EditText>(R.id.etHaLocalHost).setText("http://new.example.invalid")
        invoke("saveConnections")
        assertEquals("http://previous.example.invalid", prefs.getString("ha_local_host", null))
        assertFalse(activity.findViewById<View>(R.id.btnSave).isEnabled)
        invoke("cancelProbe")
        tokenRead.countDown()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("http://previous.example.invalid", prefs.getString("ha_local_host", null))
        assertFalse(activity.isFinishing)
    }

    @Test fun insecureRemoteNeedsExplicitConsentAndLocalHttpStaysQuiet() {
        val consent = activity.findViewById<CompoundButton>(R.id.cbAllowInsecureRemote)
        val warning = activity.findViewById<TextView>(R.id.tvHaTransportWarning)
        activity.findViewById<EditText>(R.id.etHaLocalHost).setText("http://192.168.1.20:8123")
        activity.findViewById<EditText>(R.id.etHaRemoteHost).setText("")
        assertFalse("Домашний http — без предупреждения", warning.visibility == View.VISIBLE)
        assertFalse(consent.visibility == View.VISIBLE)

        activity.findViewById<EditText>(R.id.etHaRemoteHost).setText("http://203.0.113.7:8123")
        assertTrue(warning.visibility == View.VISIBLE)
        assertTrue(consent.visibility == View.VISIBLE)
        consent.performClick()
        assertFalse("До подтверждения разрешение не включено", consent.isChecked)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(consent.isChecked)

        consent.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(consent.isChecked)
        // Разрешение — часть данных подключения: сохраняется только через проверку подключения.
        assertFalse(prefs.getBoolean(HomeAssistantAddress.PREF_ALLOW_INSECURE_REMOTE, false))
        assertTrue(invoke("haChanged") as Boolean)
    }

    @Test fun leavingAsksOnlyWhenConnectionDataIsUnsaved() {
        activity.findViewById<EditText>(R.id.etHaToken).setText("FAKE-UNSAVED")
        invoke("leave")
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        assertEquals("Продолжить редактирование", dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text)
        assertFalse(activity.isFinishing)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.isFinishing)
    }

    @Test fun aboutShowsVersionChannelAndUpdateStatusWithoutRealGithub() {
        val original = AppUpdater.depsFactory
        // Адрес не HTTPS GitHub: политика загрузчика отказывает до сети, настоящий GitHub не вызывается.
        AppUpdater.depsFactory = { ctx ->
            AppUpdater.Deps(UpdateHttp(okhttp3.OkHttpClient(), "http://127.0.0.1:9/releases"), PackageApkCheck(ctx), File(ctx.cacheDir, "u"))
        }
        try {
            navItem("about").performClick()
            assertTrue(visible(R.id.sectionAbout))
            // Номер версии меняется с каждым выпуском (формула — AppVersionTest); здесь — что на экране именно она.
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            assertEquals("Версия ${info.versionName} · сборка ${info.longVersionCode}",
                activity.findViewById<TextView>(R.id.tvAppVersion).text.toString())
            assertTrue(activity.findViewById<CompoundButton>(R.id.rbUpdateStable).isChecked)
            val status = activity.findViewById<TextView>(R.id.tvUpdateStatus)
            assertEquals("Канал: стабильный · Обновления ещё не проверялись", status.text.toString())
            activity.findViewById<CompoundButton>(R.id.rbUpdateTest).isChecked = true
            assertEquals("test", prefs.getString(AppUpdater.PREF_CHANNEL, null))
            val deadline = System.currentTimeMillis() + 10_000
            while (!status.text.contains("нет связи с GitHub") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertTrue(status.text.toString(), status.text.startsWith("Канал: тестовый · Обновления: нет связи с GitHub"))
            assertTrue(activity.findViewById<View>(R.id.btnCheckUpdates).isEnabled)
        } finally {
            AppUpdater.depsFactory = original
        }
    }

    @Test fun cleanFormLeavesWithoutQuestion() {
        invoke("leave")
        assertTrue(activity.isFinishing)
    }

    @Test fun rendersSectionsLandscape() = render("landscape", 1280, 752)

    @Config(qualifiers = "ru-rRU-w800dp-h1280dp-port-mdpi")
    @Test fun rendersSectionsPortrait() = render("portrait", 800, 1232)

    private fun render(name: String, width: Int, height: Int) {
        for ((index, key) in listOf("connections", "screen", "backups", "about").withIndex()) {
            navItem(key).performClick()
            val root = activity.findViewById<View>(android.R.id.content)
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            val file = File("build/reports/settings-sections/$name-$index.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            VisualGolden.verify(file, bitmap)
            bitmap.recycle()
        }
    }
}
