package com.example.smarthomedashboard

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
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

/**
 * Аудит «Энергоцентра», этап G: читаемость мини-плитки (точные тексты, без многоточий), сеть 230 В при 0 Вт, нулевая
 * отрисовка скрытой плитки, снимки пяти вкладок демонстрации без живого хаба, единые правила «сеть вернулась» и
 * очистка статусов команд. Снимки — build/reports/energy-center/audit-*.png.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnergyCenterAuditGTest {
    private val activity by lazy { Robolectric.buildActivity(Activity::class.java).setup().get() }

    @Before fun frames() {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
    }

    @After fun cleanup() {
        PanelMotion.dimmed = false
        ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, 1f)
    }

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

    private fun state(id: String) = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario(id), 0, EnergyMemory(), 50_000L, 1_700_000_050_000L)

    private fun flow(id: String, w: Int, h: Int) = EnergyFlowView(activity).also { v -> v.bind(state(id)); host(v, w, h); v.settle() }

    private fun save(view: View, name: String) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/reports/energy-center/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun miniTilesShowMainNumbersAndStatusWhole() {
        // Узкая высокая (плитка 360×620 px на эмуляторе 1920×1200 с плотностью 1,5 — это 240×413 dp; здесь плотность 1) и широкая.
        for ((w, h) in listOf(240 to 413, 300 to 170, 200 to 350)) {
            val v = flow("V01", w, h)
            assertEquals("${w}×$h", EnergyFlowView.Detail.MINI, v.detail)
            val texts = v.labels.map { it.text }
            listOf("СЕТЬ ЕСТЬ", "2,84 кВт", "1,62 кВт", "0 Вт", "78%", "+1,10 кВт").forEach { assertTrue("${w}×$h: «$it» в $texts", it in texts) }
            assertTrue("${w}×$h: многоточия нет: $texts", texts.none { it.endsWith("…") })
            // Подписи не вылезают за плитку.
            v.labels.forEach { l -> assertTrue("${w}×$h: ${l.text}", l.left >= -1f && l.right <= w + 1f) }
            save(v, "audit-mini-${w}x$h")
        }
    }

    @Test fun grid230VoltsAtZeroWattsIsPresentWithWaveAndNoParticles() {
        val s = state("V01")
        assertEquals(EnergyState.GridStatus.PRESENT, s.grid.status)
        assertEquals(0.0, s.grid.power.value!!, 0.0)
        assertTrue("синусоида сети", s.flows.gridWave)
        assertFalse("точек переноса по сети нет", s.flows.grid.active)
        val v = flow("V01", 960, 540)
        assertFalse(v.wireActive(EnergyFlowView.Zone.GRID))
        assertTrue("230 В" in v.labels.map { it.text })
    }

    @Test fun hiddenTileDrawsNoFrames() {
        val v = EnergyFlowView(activity)
        v.bind(state("V03"))   // с движением
        host(v, 960, 540)
        repeat(30) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        v.setHiddenBySource(true)
        shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        val before = v.frames
        repeat(120) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        assertEquals("скрытая плитка не рисует", before, v.frames)
        assertFalse(v.animating)
        PanelMotion.dimmed = true
        v.setHiddenBySource(false)
        repeat(60) { shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
        assertEquals("при затемнении — тоже", before, v.frames)
    }

    @Test fun demoTabsUseNoLiveHubAndAreCaptured() {
        val config = EnergyConfig(demo = EnergyConfig.Demo(true, "V01"))
        val card = EnergyExpandedCard(activity)
        host(card, 1100, 980)
        card.bind("Энергоцентр", config, state("V01").copy(demo = true), null)
        EnergyExpandedCard.Tab.entries.forEach { tab ->
            card.select(tab, notify = false)
            repeat(6) { shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS) }
            card.measure(View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(980, View.MeasureSpec.EXACTLY))
            card.layout(0, 0, 1100, 980)
            val texts = texts(card)
            assertTrue("$tab: вкладка не пустая", texts.isNotEmpty())
            // Без живого хаба: ни сервера HA, ни обученной ёмкости, ни истории дома.
            assertTrue("$tab: $texts", texts.none { it.contains("Сервер Home Assistant") || it.contains("Ёмкость по наблюдениям") || it.contains("История доступна с") })
            if (tab == EnergyExpandedCard.Tab.OVERVIEW) {
                // «ДЕМО» — один раз, в заголовке карточки; на схеме второй пометки нет.
                assertEquals("$tab: $texts", 1, texts.count { it == "ДЕМО" })
                assertTrue(card.flow.labels.none { it.text == "ДЕМО" })
            }
            save(card, "audit-tab-${tab.name.lowercase()}")
        }
    }

    private fun texts(v: View): List<String> = when (v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun gridBackFollowsItsDelayAndQuietHours() {
        val config = EnergyConfig(alerts = EnergyAlertConfig().with(EnergyEvent.GRID_BACK,
            EnergyAlertRule(enabled = true, sound = true, voice = true, push = true, delaySec = 60, night = false)))
        val engine = EnergyAlertEngine()
        val present = state("V01").copy(demo = false)
        val absent = state("V05").copy(demo = false)
        engine.evaluate(present, config, null, null, 0, false)
        engine.evaluate(absent, config, null, null, 1_000, false)
        val back = engine.evaluate(present, config, null, null, 2_000, quiet = true)
        assertTrue("до задержки «вернулась» не звучит", back.none { it.event == EnergyEvent.GRID_BACK })
        val later = engine.evaluate(present, config, null, null, 62_000, quiet = true)
        val fired = later.single { it.event == EnergyEvent.GRID_BACK }
        assertTrue("после задержки событие получит общая звуковая политика", fired.audioDue)
        assertFalse("тихие часы ограничивают доставку на телефон", fired.push)
        assertFalse(PanelSoundProfiles.energy(config, EnergyEvent.GRID_BACK).legacy.quiet)
        // Пропала снова до конца задержки — «вернулась» не объявляется.
        val again = EnergyAlertEngine()
        again.evaluate(present, config, null, null, 0, false); again.evaluate(absent, config, null, null, 1_000, false)
        again.evaluate(present, config, null, null, 2_000, false); again.evaluate(absent, config, null, null, 30_000, false)
        assertTrue(again.evaluate(absent, config, null, null, 90_000, false).none { it.event == EnergyEvent.GRID_BACK })
    }

    @Test fun commandStatusesOfRemovedFunctionsAreForgottenAndPendingStillTimesOut() {
        val ha = object : EnergyInputs {
            override val connected = true
            override val synced = true
            override fun state(id: String) = if (id == "select.p") "A" else null
            override fun attributes(id: String) = org.json.JSONObject().put("options", org.json.JSONArray(listOf("A", "B")))
            override fun stale(id: String) = false
        }
        var time = 0L
        val control = EnergyControlConfig("p", EnergyControlConfig.Kind.DAY_NIGHT, "Режим", "select.p")
        val config = EnergyConfig(controls = listOf(control), roles = mapOf(EnergyRoles.GRID_VOLTAGE to EnergyConfig.Role(EnergyRoles.GRID_VOLTAGE, listOf(EnergyConfig.Source("v")))))
        val cmd = EnergyCommands({ _, _, _, _, _ -> true }, { ha }, now = { time }, writeBlockedReason = null, server = { "A" },
            state = { state("V01").copy(demo = false) })
        assertNull(cmd.execute(config, control, "B", "т"))
        val hub = EnergyHub().apply { commands = cmd; io = java.util.concurrent.Executor { it.run() } }
        hub.setConfigs(listOf(config))
        hub.setConfigs(emptyList())   // последняя плитка удалена, команда ещё ждёт
        time = 60_000L
        shadowOf(Looper.getMainLooper()).idleFor(EnergyHub.HEARTBEAT_MS + 100, TimeUnit.MILLISECONDS)
        assertEquals("тайм-аут наступил и без систем", EnergyCommands.Phase.UNCONFIRMED, cmd.status("main", control)?.phase)
        cmd.retain(emptySet())
        assertNull("статус удалённой функции забыт", cmd.status("main", control))
    }
}
