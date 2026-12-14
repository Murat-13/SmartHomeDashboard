package com.example.smarthomedashboard

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.concurrent.TimeUnit

// Схема «Энергоцентра» с настоящей отрисовкой Robolectric. Снимки выдуманных сценариев — build/reports/energy-center/*.png.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnergyCenterVisualTest {
    private val activity by lazy { Robolectric.buildActivity(Activity::class.java).setup().get() }

    @org.junit.Before fun frames() {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
    }

    @After fun cleanup() {
        PanelMotion.dimmed = false
        durationScale(1f)
    }

    private fun durationScale(value: Float) = ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, value)

    private fun host(view: View, w: Int, h: Int): FrameLayout {
        val root = FrameLayout(activity)
        root.addView(view, FrameLayout.LayoutParams(w, h))
        activity.setContentView(root)
        repeat(4) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
        return root
    }

    private fun state(id: String, step: Int = 0, base: EnergyConfig = EnergyConfig(), memory: EnergyMemory = EnergyMemory(), now: Long = 50_000L) =
        EnergyDemo.state(base, EnergyDemo.scenario(id), step, memory, now, 1_700_000_000_000L + now)

    private fun view(id: String, w: Int, h: Int, step: Int = 0): EnergyFlowView {
        val view = EnergyFlowView(activity)
        view.bind(state(id, step))
        host(view, w, h)
        view.settle()
        return view
    }

    private fun save(view: View, name: String) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val file = File("build/reports/energy-center/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Подписи не выходят за плитку и не налезают друг на друга. */
    private fun assertLabelsFit(view: EnergyFlowView, name: String) {
        val labels = view.labels
        assertTrue("$name: подписей нет", labels.isNotEmpty())
        labels.forEach { l ->
            assertTrue("$name: «${l.text}» за краем (${l.left}..${l.right} из ${view.width})", l.left >= -1f && l.right <= view.width + 1f && l.top >= -1f && l.bottom <= view.height + 1f)
        }
        for (i in labels.indices) for (j in i + 1 until labels.size) {
            val a = labels[i]; val b = labels[j]
            val overlap = a.left < b.right - 1 && b.left < a.right - 1 && a.top < b.bottom - 1 && b.top < a.bottom - 1
            assertFalse("$name: «${a.text}» и «${b.text}» накладываются", overlap)
        }
    }

    private val sizes = listOf("эталон" to (1536 to 864), "стенд" to (1920 to 1200), "широкий" to (2000 to 1200), "плитка" to (960 to 540),
        "небольшая" to (560 to 320), "средняя" to (440 to 250), "мини" to (300 to 170), "портрет" to (620 to 980),
        "раскрытая" to (1100 to 980))

    @Test fun everyScenarioRendersWithoutOverlapsAtAllSizes() {
        EnergyDemo.scenarios.forEach { scenario ->
            sizes.forEach { (sizeName, size) ->
                for (step in scenario.steps.indices) {
                    val v = view(scenario.id, size.first, size.second, step)
                    val name = "${scenario.id}_${sizeName}" + if (scenario.animated) "_$step" else ""
                    if (sizeName == "эталон" || sizeName == "раскрытая" || sizeName == "портрет" || sizeName == "мини" || (sizeName == "плитка" && step == 0)) save(v, name)
                    assertLabelsFit(v, name)
                    if (sizeName != "мини") v.labels.filter { it.zone == EnergyFlowView.Zone.GRID }.forEach {
                        assertTrue("$name: вышка заезжает на «${it.text}»", v.gridIconRight() <= it.left)
                    }
                    if (sizeName != "мини" && sizeName != "портрет") {
                        // Солнце и сеть — одного размера; дом — не мельче их (на ступень крупнее, где хватает места: слово владельца 01.12).
                        val values = v.labels.filter { it.bold && it.zone in setOf(EnergyFlowView.Zone.PV, EnergyFlowView.Zone.GRID) }
                        assertEquals("$name: мощность солнца и сети одного размера: ${values.map { it.text to it.size }}", 1, values.map { it.size }.distinct().size)
                        val house = v.labels.filter { it.bold && it.zone == EnergyFlowView.Zone.HOUSE }
                        assertTrue("$name: мощность дома не мельче: ${house.map { it.text to it.size }}", house.all { h -> values.all { h.size >= it.size - 0.01f } })
                    }
                }
            }
        }
    }

    @Test fun largeFontAndLongNumbersStillFit() {
        activity.resources.configuration.fontScale = 1.5f
        val base = EnergyConfig(inverterName = "Гибридный инвертор", inverterModel = "ANENJI ANJ-HHS-11KW-48V",
            display = EnergyConfig.Display(batteryLabel = "Аккумулятор LiFePO₄ 16S 280 А·ч"))
        listOf(1536 to 864, 960 to 540, 620 to 980).forEach { (w, h) ->
            val view = EnergyFlowView(activity)
            val scenario = EnergyDemo.Scenario("big", "", listOf(EnergyDemo.Step(mapOf("grid_voltage" to "230", "grid_power" to "-12345", "grid_frequency" to "50.04",
                "pv_power" to "123456", "pv1_voltage" to "512.5", "pv2_voltage" to "498.2", "house_power" to "99999", "house_voltage" to "231.4",
                "house_frequency" to "49.98", "bat_power" to "-10250", "bat_voltage" to "51.25", "bat_soc" to "100", "inv_mode" to "Solar Battery Utility"))))
            view.bind(EnergyDemo.state(base, scenario, 0, EnergyMemory(), 0, 0))
            host(view, w, h)
            assertLabelsFit(view, "крупный шрифт ${w}x$h")
            assertTrue("${w}x$h: ${view.labels.map { it.text }}", view.labels.any { it.text == "123 кВт" })
            save(view, "большие_числа_${w}x$h")
        }
        activity.resources.configuration.fontScale = 1f
    }

    @Test fun referenceSceneShowsSketchNumbersAndOnlyConfirmedFlows() {
        val v = view("V01", 1536, 864)
        val texts = v.labels.map { it.text }
        listOf("СЕТЬ ЕСТЬ", "2,84 кВт", "0 Вт", "1,62 кВт", "78%", "+1,10 кВт", "52,8 В · ", "Δ 18 мВ", "≈ 11,7 кВт·ч", "До 100% ≈ 3 ч", "Резерв 30%", "50,0 Гц",
            "P1 200 В · P2 199 В", "230 В", "Инвертор", "ДЕМО").forEach { assertTrue("нет подписи «$it» среди $texts", it in texts) }
        assertTrue(texts.any { it.contains("до резерва 7,2 кВт·ч") })
        assertFalse("при 0 Вт по проводу сети точки не бегут", v.wireActive(EnergyFlowView.Zone.GRID))
        assertTrue("сеть есть — синусоида остаётся", v.waveShown(EnergyFlowView.Zone.GRID))
        assertTrue(v.waveShown(EnergyFlowView.Zone.HOUSE))
        assertFalse("постоянный ток — без синусоиды", v.waveShown(EnergyFlowView.Zone.PV) || v.waveShown(EnergyFlowView.Zone.BATTERY))
        assertTrue(v.wireActive(EnergyFlowView.Zone.PV) && v.wireInward(EnergyFlowView.Zone.PV))
        assertTrue(v.wireActive(EnergyFlowView.Zone.HOUSE))
        assertTrue("заряд: точки идут от инвертора к АКБ", v.wireActive(EnergyFlowView.Zone.BATTERY) && !v.wireInward(EnergyFlowView.Zone.BATTERY))
        // Не по знаку, а по месту: при заряде точки бегут к батарее, спуск провода — правее блока «Внешняя сеть».
        val toward = v.wireHeading(EnergyFlowView.Zone.BATTERY)
        val bat = v.zoneRect(EnergyFlowView.Zone.BATTERY)
        assertEquals("заряд: точки бегут к верху батареи", bat.top, toward[1], 2f)
        assertTrue("провод АКБ не под блоком сети", toward[0] > v.zoneRect(EnergyFlowView.Zone.GRID).right + 10f)
        assertEquals(0.78f, v.socFill, 1e-4f)
        assertFalse(v.bypassShown)
        // Маркер резерва и край заливки — на одной шкале 0–100.
        val reserve = v.labels.first { it.text == "Резерв 30%" }
        val body = v.zoneRect(EnergyFlowView.Zone.BATTERY)
        assertTrue(reserve.left > body.left + body.width() * 0.28f && reserve.left < body.left + body.width() * 0.36f)
        assertTrue(v.contentDescription.contains("Сеть есть") && v.contentDescription.contains("78%"))
    }

    @Test fun cellImbalanceSitsNextToBatteryVoltageInSameFontAndTurnsAmberOverLimit() {
        listOf(1536 to 864, 960 to 540, 620 to 980, 1100 to 980).forEach { (w, h) ->
            val v = view("V01", w, h)
            val volts = v.labels.first { it.zone == EnergyFlowView.Zone.BATTERY && it.text.startsWith("52,8 В") }
            val cells = v.labels.first { it.zone == EnergyFlowView.Zone.BATTERY && it.text.startsWith("Δ 18 мВ") }
            assertEquals("${w}x$h: шрифт разбаланса = шрифт напряжения", volts.size, cells.size, 0.01f)
            assertEquals(volts.baseline, cells.baseline, 0.01f)
            assertTrue("${w}x$h: разбаланс справа от напряжения", cells.left >= volts.right - 1f)
            assertEquals(EnergyFlowView.TEXT, cells.color)
        }
        // Разбаланс выше порога оповещения — янтарный.
        val scenario = EnergyDemo.Scenario("cells", "", listOf(EnergyDemo.Step(mapOf("bat_power" to "-800", "bat_voltage" to "51.6", "bat_soc" to "40",
            "bat_cell_min" to "3.180", "bat_cell_max" to "3.315"))))
        val v = EnergyFlowView(activity)
        v.bind(EnergyDemo.state(EnergyConfig(), scenario, 0, EnergyMemory(), 0, 0))
        host(v, 1536, 864)
        val cells = v.labels.first { it.text.startsWith("Δ 135 мВ") }
        assertEquals(EnergyFlowView.AMBER, cells.color)
        save(v, "разбаланс_ячеек")
    }

    @Test fun outageSceneIsRedWithoutGridWaveAndHouseStaysPowered() {
        val v = view("V05", 1536, 864)
        val texts = v.labels.map { it.text }
        assertTrue("СЕТИ НЕТ" in texts)
        assertTrue(texts.any { it.startsWith("Нет 47 мин") })
        assertEquals(EnergyFlowView.RED, v.labels.first { it.text == "СЕТИ НЕТ" }.color)
        assertFalse(v.waveShown(EnergyFlowView.Zone.GRID) || v.wireActive(EnergyFlowView.Zone.GRID))
        assertTrue(v.wireActive(EnergyFlowView.Zone.HOUSE) && v.waveShown(EnergyFlowView.Zone.HOUSE))
        assertTrue("разряд: точки идут от АКБ к инвертору", v.wireActive(EnergyFlowView.Zone.BATTERY) && v.wireInward(EnergyFlowView.Zone.BATTERY))
        assertEquals("разряд: точки бегут к низу инвертора", v.zoneRect(EnergyFlowView.Zone.INVERTER).bottom,
            v.wireHeading(EnergyFlowView.Zone.BATTERY)[1], 2f)
        assertTrue(v.windowLight > 0.9f)
    }

    @Test fun unknownStatesAreGreyNotZeroOrRed() {
        val soc = view("V16", 1536, 864)
        assertTrue(soc.socFill < 0f)
        assertEquals(EnergyFlowView.NEUTRAL, soc.labels.first { it.zone == EnergyFlowView.Zone.BATTERY && it.text == "—" }.color)
        val grid = view("V20", 1536, 864)
        assertTrue("НЕТ ДАННЫХ" in grid.labels.map { it.text })
        assertEquals(EnergyFlowView.NEUTRAL, grid.labels.first { it.text == "НЕТ ДАННЫХ" }.color)
        assertFalse(grid.waveShown(EnergyFlowView.Zone.GRID))
        val offline = view("V18", 1536, 864)
        assertTrue(EnergyFlowView.Zone.entries.filter { it != EnergyFlowView.Zone.STATUS && it != EnergyFlowView.Zone.INVERTER }.none { offline.wireActive(it) })
        assertEquals("последнее известное — серым", EnergyFlowView.NEUTRAL, offline.labels.first { it.text == "2,84 кВт" }.color)
    }

    @Test fun deEnergizedHouseHasDarkWindowAndBypassOnlyWhenConfirmed() {
        val dark = view("V09", 1536, 864)
        assertEquals(0f, dark.windowLight, 0f)
        assertFalse(dark.waveShown(EnergyFlowView.Zone.HOUSE))
        assertTrue("без питания" in dark.labels.map { it.text })
        val bypass = view("V10", 1536, 864)
        assertTrue(bypass.bypassShown)
        assertFalse(bypass.wireActive(EnergyFlowView.Zone.HOUSE) || bypass.wireActive(EnergyFlowView.Zone.GRID))
        assertFalse(view("V11", 1536, 864).bypassShown)
        val lights = (0..2).map { view("V23", 960, 540, it).windowLight }
        assertTrue(lights[0] > 0.9f && lights[1] == 0f && lights[2] in 0.2f..0.5f)
    }

    @Test fun speedAndDensityGrowWithPowerUpToTenKilowatts() {
        val speeds = (0..4).map { view("V14", 1536, 864, it).wireSpeed(EnergyFlowView.Zone.GRID) }
        val gaps = (0..4).map { view("V14", 1536, 864, it).wireGap(EnergyFlowView.Zone.GRID) }
        assertTrue("скорости $speeds", speeds.take(4).zipWithNext().all { (a, b) -> b > a })
        assertTrue("промежутки $gaps", gaps.take(4).zipWithNext().all { (a, b) -> b < a })
        assertEquals("12 кВт выглядит как 10 кВт", speeds[3], speeds[4], 1e-3f)
        assertTrue("число при этом не обрезано", "12,0 кВт" in view("V14", 1536, 864, 4).labels.map { it.text })
    }

    @Test fun directionChangeSlowsStopsAndReverses() {
        val memory = EnergyMemory()
        val v = EnergyFlowView(activity)
        v.bind(state("V13", 0, memory = memory))
        host(v, 1536, 864)
        v.settle()
        assertFalse(v.wireInward(EnergyFlowView.Zone.BATTERY))
        val before = v.wireSpeed(EnergyFlowView.Zone.BATTERY)
        v.bind(state("V13", 2, memory = memory, now = 60_000L))
        v.step(0.05f)
        assertFalse("сначала замедление в прежнюю сторону", v.wireInward(EnergyFlowView.Zone.BATTERY))
        assertTrue(v.wireSpeed(EnergyFlowView.Zone.BATTERY) < before)
        repeat(40) { v.step(0.05f) }
        assertTrue("затем разгон в обратную", v.wireInward(EnergyFlowView.Zone.BATTERY) && v.wireActive(EnergyFlowView.Zone.BATTERY))
        // Ожидание: точки гаснут, старое направление не остаётся.
        v.bind(state("V13", 1, memory = memory, now = 70_000L))
        repeat(30) { v.step(0.05f) }
        assertFalse(v.wireActive(EnergyFlowView.Zone.BATTERY))
        assertEquals(0f, v.wireSpeed(EnergyFlowView.Zone.BATTERY), 0f)
    }

    @Test fun lostDataRemovesMotionAtOnce() {
        val v = view("V01", 1536, 864)
        assertTrue(v.wireActive(EnergyFlowView.Zone.PV))
        v.bind(state("V19"))
        assertFalse("поток без данных не «дотекает»", v.wireActive(EnergyFlowView.Zone.PV))
        assertEquals(0f, v.wireSpeed(EnergyFlowView.Zone.PV), 0f)
    }

    @Test fun animationRunsOnlyWhileVisibleAndRespectsFrameLimit() {
        val v = EnergyFlowView(activity)
        v.bind(state("V01"))
        host(v, 960, 540)
        assertTrue(v.animating)
        v.setHiddenBySource(true)
        assertFalse("скрыта раскрытием — кадров нет", v.animating)
        v.setHiddenBySource(false)
        assertTrue(v.animating)
        PanelMotion.dimmed = true
        assertFalse("экран затемнён — кадров нет", v.animating)
        PanelMotion.dimmed = false
        assertTrue(v.animating)
        v.visibility = View.INVISIBLE
        assertFalse(v.animating)
        v.visibility = View.VISIBLE
        v.configure(EnergyConfig.Fps.OFF, weather = true, hint = true)
        assertFalse("«Без движения»", v.animating)
        v.configure(EnergyConfig.Fps.F15, weather = true, hint = true)
        assertTrue(v.animating)
        assertEquals(15, v.frameLimit())
        // Предел 15 кадров/с: между нарисованными кадрами не меньше 1/15 с (по часам кадров), лишние кадры экрана пропускаются.
        var clock = 1_000_000L
        v.uptime = { clock }
        val start = v.frames
        repeat(120) { clock += 16; shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        val drawn = v.frames - start
        assertTrue("кадров за 1,92 с: $drawn", drawn in 12..30)
        v.configure(EnergyConfig.Fps.F60, weather = true, hint = true)
        val start60 = v.frames
        val ticks60 = v.ticks
        repeat(120) { clock += 16; shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        // При 60 кадрах/с рисуется каждый кадр экрана (в тестовой среде их приходит мало — сравниваем с числом пришедших).
        assertEquals(60, v.frameLimit())
        assertEquals(v.ticks - ticks60, v.frames - start60)
        assertTrue(v.ticks - ticks60 > 0)
        (v.parent as FrameLayout).removeView(v)
        assertFalse("снята с экрана — аниматор освобождён", v.animating)
    }

    @Test fun autoUsesThirtyFramesEvenWithoutVideoAndStopsWhenHidden() {
        val v = EnergyFlowView(activity)
        v.bind(state("V01"))
        host(v, 960, 540)
        val start = v.frames
        repeat(125) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        assertTrue("за 2 с: ${v.frames - start}", v.frames - start in 58..62)
        val before = v.frames
        // Продвигаем VSYNC с тем же шагом 16 мс. Дополнительно подаём окно видео каждые 3 кадра.
        repeat(125) {
            if (it % 3 == 0) v.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
        assertTrue("видео не меняет частоту", v.frames - before in 58..62)
        v.setHiddenBySource(true)
        val hidden = v.frames
        repeat(31) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        assertEquals(hidden, v.frames)
        v.setHiddenBySource(false)
        repeat(31) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        assertTrue(v.frames - hidden in 14..16)
    }

    @Test fun autoCadenceMatchesVsyncAndSkipsMissedFrames() {
        for (hz in listOf(60, 90, 120)) {
            val cadence = AnimationCadence()
            for (fps in listOf(30, 15, 30)) {
                val frames = (0 until hz).filter { cadence.due(it * 1_000_000_000L / hz, fps) }
                assertEquals((0 until hz step (hz / fps)).toList(), frames)
            }
            assertTrue(cadence.due(3_000_000_000L, 30))
            assertFalse(cadence.due(3_010_000_000L, 30))
        }
    }

    @Test fun systemAnimationsOffGivesStaticPicture() {
        durationScale(0f)
        val v = EnergyFlowView(activity)
        v.bind(state("V01"))
        host(v, 960, 540)
        assertFalse(v.animating)
        assertEquals("без анимаций заливка сразу на месте", 0.78f, v.socFill, 1e-4f)
        assertTrue(v.wireActive(EnergyFlowView.Zone.PV))
    }

    @Test fun nothingMovesWhenNothingFlowsAndNoAc() {
        val v = EnergyFlowView(activity)
        v.bind(state("V09"))
        host(v, 960, 540)
        v.settle()
        // Сети нет: остаётся только спокойная пульсация сетевого блока.
        assertTrue(v.animating)
        v.bind(state("V18"))
        repeat(200) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        assertFalse("нет связи: ни волн, ни точек — кадры не нужны (wants=${v.wantsFramesNow()}, свет ${v.windowLight}, заряд ${v.socFill})", v.animating)
    }

    @Test fun detailLevelFollowsTileSize() {
        assertEquals(EnergyFlowView.Detail.FULL, view("V01", 1536, 864).detail)
        assertEquals(EnergyFlowView.Detail.MEDIUM, view("V01", 440, 250).detail)
        val mini = view("V01", 300, 170)
        assertEquals(EnergyFlowView.Detail.MINI, mini.detail)
        // Главное остаётся и на маленькой плитке: статус сети, три мощности, заряд и знак АКБ.
        listOf("СЕТЬ ЕСТЬ", "2,84 кВт", "1,62 кВт", "0 Вт", "78%", "+1,10 кВт").forEach { assertTrue(it, it in mini.labels.map { l -> l.text }) }
        assertTrue(view("V01", 620, 980).tall)
        assertNotNull(view("V01", 1536, 864).zoneAt(1536 * 0.5f, 864 * 0.4f))
        assertEquals(EnergyFlowView.Zone.BATTERY, view("V01", 1536, 864).zoneAt(1536 * 0.5f, 864 * 0.8f))
    }

    @Test fun compactCardPlaysDemoWithoutAskingThePanel() {
        var asked = 0
        val card = EnergyCenterCard(activity)
        card.refresh = { asked++ }
        card.bind(EnergyConfig(demo = EnergyConfig.Demo(true, "V05"))) { asked += 100; throw AssertionError("в демонстрации данные дома не читаются") }
        host(card, 960, 540)
        assertTrue(card.flow.boundState!!.demo)
        assertEquals(EnergyState.GridStatus.ABSENT, card.flow.boundState!!.grid.status)
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        // Панель зовётся раз в секунду (раскрытая карточка показывает тот же шаг), но данные дома при этом не читаются.
        assertTrue("обращений: $asked", asked in 2..4)
        asked = 0
        // Обычный режим: состояние даёт панель, раз в 15 с плитка просит пересчитать подписи со временем.
        card.bind(EnergyConfig()) { state("V02").copy(demo = false) }
        assertFalse(card.flow.boundState!!.demo)
        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.SECONDS)
        assertTrue(asked in 1..2)
    }
}
