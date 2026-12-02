package com.example.smarthomedashboard

import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Looper
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Общее меню настроек (docs/design-dusk.md): переходы не закрывают чужие экраны, фон находится и на Android 15+. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-rRU-w1280dp-h800dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsHubTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun gates(fromHub: Boolean): GatesActivity {
        val intent = Intent(context, GatesActivity::class.java)
        if (fromHub) intent.putExtra("settings_hub_from", true)
        // Как в GatesUiTest: PIN заранее «выключен», иначе фоновая проверка PIN в общем прогоне успевала закрыть
        // экран раньше касаний теста.
        val controller = Robolectric.buildActivity(GatesActivity::class.java, intent)
        val a = controller.create().get()
        org.robolectric.util.ReflectionHelpers.setField(a, "pinGateAccess", PinAccess(object : PinAccess.Storage {
            override fun read() = PinAccess.State(null, null)
            override fun write(state: PinAccess.State) = true
        }, object : PinAccess.Legacy { override fun read(): String? = null; override fun remove() = true },
            clock = object : PinAccess.Clock { override fun elapsed() = 0L; override fun boot() = "test" }, worker = {}))
        controller.start().resume()
        weatherAwait { org.robolectric.util.ReflectionHelpers.getField<Boolean>(a, "pinAuthorized") }
        shadowOf(Looper.getMainLooper()).idle()
        return a
    }

    private fun item(activity: GatesActivity, key: String): View =
        activity.window.decorView.findViewWithTag("hub_$key")

    @Test fun sectionFromScreenOpenedOutsideSettingsDoesNotCloseAnything() {
        // Например, «Калитки» открыты из редактора домофона: под ними редактор, а не «Настройки».
        val activity = gates(fromHub = false)
        item(activity, "screen").performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(SettingsActivity::class.java.name, started.component!!.className)
        assertEquals(0, started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)
        assertFalse(activity.isFinishing)
    }

    @Test fun sectionFromScreenOpenedFromSettingsReturnsToThem() {
        val activity = gates(fromHub = true)
        item(activity, "screen").performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertEquals(1, started.getIntExtra(SettingsActivity.EXTRA_SECTION, -1))
        assertTrue(activity.isFinishing)
    }

    @Test fun doubleTapOpensNextScreenOnce() {
        val activity = gates(fromHub = true)
        item(activity, "tablet").performClick()
        item(activity, "tablet").performClick()
        val first = shadowOf(activity).nextStartedActivity
        assertEquals(TabletActivity::class.java.name, first.component!!.className)
        assertTrue("признак «из Настроек» передаётся дальше", first.getBooleanExtra("settings_hub_from", false))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun nextScreenKnowsWhereWeCameFromSoRailAndGlowCanFlow() {
        val activity = gates(fromHub = true)
        item(activity, "tablet").performClick()
        val next = shadowOf(activity).nextStartedActivity
        assertEquals("gates", next.getStringExtra(SettingsHub.EXTRA_FROM_KEY))
    }

    @Test fun railPillSitsUnderSelectedItemAndContentRevealsFully() {
        val activity = gates(fromHub = true)
        val rail = activity.window.decorView.findViewWithTag<SettingsHub.RailList>("hub_rail")
        val root = activity.window.decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1280, 800)
        val selected = rail.getChildAt(SettingsHub.pages.indexOfFirst { it.key == "gates" })
        assertTrue(selected.isSelected)
        val content = activity.window.decorView.findViewWithTag<View>("hub_heading").parent as View
        SettingsHub.reveal(content)
        assertEquals(0f, content.alpha)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertEquals(1f, content.alpha)
        assertEquals(0f, content.translationY)
    }

    @Test fun backdropIsFoundInsideLayeredWindowBackground() {
        // Android 15+: SystemBarInsets кладёт фон окна в LayerDrawable — цвет раздела должен меняться и там.
        val activity = gates(fromHub = true)
        val backdrop = ModernBackdrop(activity)
        activity.window.setBackgroundDrawable(LayerDrawable(arrayOf(backdrop, ColorDrawable(0))))
        assertSame(backdrop, ModernBackdrop.of(activity))
    }
}
