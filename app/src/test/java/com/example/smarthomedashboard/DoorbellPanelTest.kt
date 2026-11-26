package com.example.smarthomedashboard

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.example.smarthomedashboard.data.TileEntity
import com.example.smarthomedashboard.data.TileManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.TimeUnit

// Настоящие MainActivity, контроллер панели и ViewModel: плитка «Домофон» на панели, раскрытие, звонок на панели.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], shadows = [PanelSessionResources::class])
@LooperMode(LooperMode.Mode.PAUSED)
class DoorbellPanelTest {
    private val activity by lazy { Robolectric.buildActivity(MainActivity::class.java).get().apply { pinGestureFixture(this) } }
    private val manager by lazy { TileManager(activity) }
    private val panel by lazy { FrameLayout(activity) }
    private val viewModel get() = MainActivity::class.java.getDeclaredMethod("getViewModel")
        .apply { isAccessible = true }.invoke(activity) as MainViewModel
    private val controller get() = MainActivity::class.java.getDeclaredMethod("getPanelController")
        .apply { isAccessible = true }.invoke(activity) as DashboardPanelController
    private val state get() = ReflectionHelpers.getField<MutableStateFlow<MainUiState>>(viewModel, "_uiState")
    private val config = DoorbellConfig(camera = "camera.door", visitor = "binary_sensor.door_visitor", lock = "lock.gate")

    @Before fun noSession() = PinSecurityUi.session.revoke()
    @After fun cleanup() {
        PinSecurityUi.session.revoke()
        DoorbellMove.clear()
        DoorbellHub.actions = null
        DoorbellHub.connection = null
        DoorbellHub.detach()
    }

    private fun open(tileConfig: DoorbellConfig = config) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        activity.setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        activity.resources.displayMetrics.widthPixels = 1920
        activity.resources.displayMetrics.heightPixels = 1200
        manager.saveTiles(listOf(TileEntity("door", DoorbellConfig.TYPE, "grid", "Калитка", 40, 140, 1, 1,
            config = tileConfig.writeTo("""{"button_size":500,"widget_height":420}"""))))
        ReflectionHelpers.setField(activity, "tileManager", manager)
        ReflectionHelpers.setField(activity, "bottomPanel", panel)
        ReflectionHelpers.setField(activity, "dimOverlay", View(activity).apply { visibility = View.GONE })
        ReflectionHelpers.setField(activity, "yandexWeatherManager", YandexWeatherManager(activity))
        val root = FrameLayout(activity)
        root.addView(panel)
        activity.window.setContentView(root)
        ReflectionHelpers.setField(activity.delegate, "mSubDecorInstalled", true)
        ReflectionHelpers.setField(activity.delegate, "mWindow", activity.window)
        ArchitectureTestAccess.methods(activity).single { it.name == "connectDoorbells" }.apply { isAccessible = true }.invoke(activity)
        DoorbellHub.attach(activity.application)
        state.value = state.value.copy(haSession = HaSession(connected = true))
        viewModel.onStatesSnapshot(listOf(HaEntityState("camera.door", "idle", org.json.JSONObject()),
            HaEntityState("binary_sensor.door_visitor", "off", org.json.JSONObject()),
            HaEntityState("lock.gate", "locked", org.json.JSONObject())))
        state.value = state.value.copy(haSession = HaSession(connected = true, synced = true))
        ArchitectureTestAccess.methods(activity).single { it.name == "refreshBottomPanel" && it.parameterTypes.isEmpty() }
            .apply { isAccessible = true }.invoke(activity)
        layout()
        DoorbellHub.onState(manager.getAllTiles(), BatteryReadings.from(state.value))
    }

    private fun layout() {
        for (i in 0 until panel.childCount) {
            val v = panel.getChildAt(i)
            v.measure(View.MeasureSpec.makeMeasureSpec(v.layoutParams.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(v.layoutParams.height, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, v.layoutParams.width, v.layoutParams.height)
        }
    }

    private fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(16L, left)
            shadowOf(Looper.getMainLooper()).idleFor(step, TimeUnit.MILLISECONDS)
            left -= step
        }
    }

    private fun tile() = panel.findViewWithTag<FrameLayout>("door")
    private fun card(): DoorbellCard = tile().findViewWithTag("door_compact")

    private fun tap(view: View) {
        val time = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEachIndexed { i, action ->
            val e = MotionEvent.obtain(time, time + i, action, 20f, 20f, 0)
            try { view.dispatchTouchEvent(e) } finally { e.recycle() }
        }
    }

    @Test fun tileIsFourByThreeAndShowsStatus() {
        open()
        assertEquals("Сохранённый прямоугольник вписан в 4:3", 500, tile().layoutParams.width)
        assertEquals(375, tile().layoutParams.height)
        assertEquals("Калитка", card().findViewWithTag<TextView>("door_title").text.toString())
        assertEquals("В сети", card().findViewWithTag<TextView>("door_status").text.toString())
        assertEquals("Звонков не было", card().findViewWithTag<TextView>("door_last").text.toString())
    }

    @Test fun tapExpandsWithSoundAndAutoCollapseSetting() {
        open()
        tap(tile())
        advance(400)
        assertTrue(controller.modernExpansion.isOpen)
        val expanded = controller.modernExpansion.card as DoorbellCard
        assertTrue(expanded.expanded)
        assertFalse("Раскрытая — со звуком", expanded.video.muted)
        assertNotNull("По умолчанию сворачивается сама", controller.modernExpansion.collapseAt)
    }

    @Test fun autoCollapseCanBeTurnedOff() {
        open(config.copy(autoCollapse = false))
        tap(tile())
        advance(400)
        assertTrue(controller.modernExpansion.isOpen)
        assertNull("«Сворачивать автоматически» выключено", controller.modernExpansion.collapseAt)
    }

    /**
     * Поворот экрана (решение владельца 23.11.2026): плитка и раскрытая карточка домофона — те же объекты до и после,
     * поэтому видео не подключается заново, а разговор не обрывается. Раньше старый экран закрывал обе карточки
     * (плееры и разговор), новый создавал свои — «Подключение…» на секунду.
     */
    @Test fun rotationKeepsTileAndExpandedCardAlive() {
        open()
        tap(tile())
        advance(400)
        val compact = card()
        val expanded = controller.modernExpansion.card as DoorbellCard
        fun talkClosed(): Boolean =
            ReflectionHelpers.getField(ReflectionHelpers.getField<DoorbellTalk>(expanded, "talk"), "disposed")

        // Старый экран уходит ради поворота (то же делает MainActivity.onDestroy).
        controller.rememberForRecreation(changingConfigurations = true)
        controller.clearPanelInteractions()
        assertEquals("плитка и раскрытая карточка ждут новый экран", 2, DoorbellMove.waiting)
        assertTrue(expanded.video.moving && compact.video.moving)
        assertFalse("разговор раскрытой карточки не закрыт", talkClosed())

        // Новый экран строит панель и снова раскрывает карточку.
        ArchitectureTestAccess.methods(activity).single { it.name == "refreshBottomPanel" && it.parameterTypes.isEmpty() }
            .apply { isAccessible = true }.invoke(activity)
        layout()
        advance(100)
        assertSame("плитка — та же карточка: её плеер не закрывался", compact, card())
        // Панель после поворота раскрывает карточку сама, после первых кадров нового окна; в этом тесте панель не в
        // окне, и отложенный вызов не выполнится — раскрываем тем же путём, касанием.
        tap(tile())
        advance(50)
        assertTrue("карточка снова раскрыта", controller.modernExpansion.isOpen)
        assertSame("раскрытая — та же карточка: видео, звук и разговор продолжаются", expanded, controller.modernExpansion.card)
        assertEquals("встала на место сразу, без роста из плитки", 1f, expanded.scaleX, 0.001f)
        assertEquals(1f, expanded.alpha, 0.001f)
        assertFalse(talkClosed())
        assertEquals(0, DoorbellMove.waiting)
        assertNotNull("кнопки новый экран привязал заново", expanded.onArchive)
        advance(DoorbellMove.HOLD_MS + 500)
        assertFalse("срок ожидания забранные карточки не трогает", talkClosed())

        // Обычное закрытие экрана (не поворот) — всё закрывается, как раньше.
        controller.rememberForRecreation(changingConfigurations = false)
        controller.clearPanelInteractions()
        assertEquals(0, DoorbellMove.waiting)
        assertTrue(talkClosed())
    }

    /**
     * Листание страниц (замечание владельца 26.11.2026: плитка камеры на пару десятых секунды чёрная): плитка с идущим видео — одна и
     * та же карточка на странице, в превью при листании и снова на странице; новые плееры не создаются.
     */
    @Test fun pageSwipeKeepsTheSameVideoTile() {
        open()
        val first = card()
        controller.addPage()
        // Ушли на соседнюю страницу: плитка ждёт, не закрыта.
        controller.showScreen(1, keepVideo = true)
        assertEquals(1, DoorbellMove.waiting)
        assertTrue(first.video.moving)
        // Листаем обратно: превью страницы берёт ту же карточку…
        val peek = FrameLayout(activity)
        controller.renderPeek(0, peek)
        assertSame(first, peek.findViewWithTag<DoorbellCard>("door_compact"))
        assertEquals(0, DoorbellMove.waiting)
        // …а страница забирает её из превью: плитки превью на этом месте уже нет, под ней — настоящая.
        controller.parkPeekVideo(peek)
        assertNull(peek.findViewWithTag<View>("door"))
        controller.showScreen(0, keepVideo = true)
        layout()
        assertSame("та же карточка: плеер не закрывался", first, card())
        assertEquals(0, DoorbellMove.waiting)
        // Обычная смена экрана (не листание) лишние плитки закрывает сразу, как раньше.
        controller.showScreen(1)
        assertEquals(0, DoorbellMove.waiting)
    }

    @Test fun ringOnPanelOpensWindowAndCountsMissedUntilSeen() {
        open()
        DoorbellHub.RingUi.resumed(activity)
        viewModel.onEntityStateChanged("binary_sensor.door_visitor", "on", org.json.JSONObject())
        DoorbellHub.onState(manager.getAllTiles(), BatteryReadings.from(state.value))
        advance(400)
        val window = DoorbellHub.RingUi.current
        assertNotNull("На панели окно звонка открывается сразу", window)
        assertTrue(window!!.isShowing)
        assertSame(activity, window.host)
        assertEquals(1, DoorbellHub.missed("door"))
        assertEquals("Звонят в калитку", card().findViewWithTag<TextView>("door_status").text.toString())
        window.findViewWithTag<View>("door_close").performClick()
        advance(400)
        assertNull(DoorbellHub.RingUi.current)
        assertEquals("Касание окна — звонок увиден", 0, DoorbellHub.missed("door"))
    }
}
