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
        return Robolectric.buildActivity(GatesActivity::class.java, intent).create().start().resume().get()
            .also { shadowOf(Looper.getMainLooper()).idle() }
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

    @Test fun backdropIsFoundInsideLayeredWindowBackground() {
        // Android 15+: SystemBarInsets кладёт фон окна в LayerDrawable — цвет раздела должен меняться и там.
        val activity = gates(fromHub = true)
        val backdrop = ModernBackdrop(activity)
        activity.window.setBackgroundDrawable(LayerDrawable(arrayOf(backdrop, ColorDrawable(0))))
        assertSame(backdrop, ModernBackdrop.of(activity))
    }
}
