package com.example.smarthomedashboard

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/**
 * Находки первого запуска на настоящем доме (01.12.2026): заряд АКБ, который в HA не менялся часами при малой мощности;
 * единица температуры «C°»; заглавная буква посреди фразы в подписи под статусом; сводка «Данные».
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnergyCenterFieldTest {
    private val hour = 3_600_000L
    private fun unconfirmed(ageMs: Long) = EnergyMeasure(57.0, quality = EnergyQuality.UNCONFIRMED, reason = "не обновлялось 5 ч", ageMs = ageMs)

    @Test fun steadySocIsConfirmedByBatteryPower() {
        val small = EnergyMeasure(-20.0, quality = EnergyQuality.VALID)
        // 20 Вт × 5,5 ч = 0,11 кВт·ч < 1 % от 14,3 кВт·ч: заряд и не должен был измениться.
        assertEquals(EnergyQuality.VALID, EnergyModel.steadySoc(unconfirmed(11 * hour / 2), small, 14.3).quality)
        // 500 Вт × 5,5 ч — заряд обязан был сдвинуться: остаётся «не подтверждено».
        assertEquals(EnergyQuality.UNCONFIRMED, EnergyModel.steadySoc(unconfirmed(11 * hour / 2), EnergyMeasure(-500.0, quality = EnergyQuality.VALID), 14.3).quality)
        // Без свежей мощности или без ёмкости подтверждать нечем.
        assertEquals(EnergyQuality.UNCONFIRMED, EnergyModel.steadySoc(unconfirmed(hour), small.copy(quality = EnergyQuality.UNCONFIRMED), 14.3).quality)
        assertEquals(EnergyQuality.UNCONFIRMED, EnergyModel.steadySoc(unconfirmed(hour), small, 0.0).quality)
        // Просроченный heartbeat или метка устройства (STALE) так не обходятся.
        val stale = EnergyMeasure(57.0, quality = EnergyQuality.STALE, reason = "нет подтверждения 5 ч", ageMs = hour)
        assertEquals(EnergyQuality.STALE, EnergyModel.steadySoc(stale, small, 14.3).quality)
    }

    @Test fun voltageWarningKeepsGridPresentTitle() {
        val grid = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V01"), 0, EnergyMemory(), 50_000L, 1_700_000_050_000L).grid
        // 245 В — порог предупреждения: сеть есть, причина — в подписи; «неисправна» — только аварийный уровень.
        assertEquals("СЕТЬ ЕСТЬ", grid.copy(status = EnergyState.GridStatus.FAULTY, level = EnergyState.Level.WARN).title)
        assertEquals("СЕТЬ НЕИСПРАВНА", grid.copy(status = EnergyState.GridStatus.FAULTY, level = EnergyState.Level.CRIT).title)
    }

    @Test fun celsiusSpellingsAreAccepted() {
        listOf("°C", "C°", "℃", "°С").forEach { assertEquals(it, 1.0, EnergyUnits.factor(EnergyRoles.Kind.TEMPERATURE, it)) }
        assertNull(EnergyUnits.factor(EnergyRoles.Kind.TEMPERATURE, "%"))
    }

    @Test fun wrappedHintKeepsLowercaseInTheMiddleOfSentence() {
        // Иначе Robolectric подаёт бесконечные VSYNC без продвижения виртуальных часов.
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val state = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V01"), 0, EnergyMemory(), 50_000L, 1_700_000_050_000L)
            .copy(hint = "Дом питается от батареи и сети")
        val v = EnergyFlowView(activity).apply { bind(state) }
        val root = FrameLayout(activity).apply { addView(v, FrameLayout.LayoutParams(960, 540)) }
        activity.setContentView(root)
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 960, 540)
        }
        v.settle()
        val texts = v.labels.map { it.text }
        assertTrue(texts.toString(), texts.none { it.startsWith("Батареи") })
        assertTrue(texts.toString(), texts.any { it.startsWith("Дом питается") })
    }
}
