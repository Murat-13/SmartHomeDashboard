package com.example.smarthomedashboard.deep

import android.view.View
import android.widget.SeekBar
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.smarthomedashboard.DoorbellConfig
import com.example.smarthomedashboard.PanelAlerts
import com.example.smarthomedashboard.PanelSoundProfiles
import com.example.smarthomedashboard.VoiceAlertSettings
import com.example.smarthomedashboard.VoiceAlertsActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PanelSoundDeepTest {
    @Test fun masterMuteAndMissingMelodyFallbackUseTheSamePathAsTheDoorbell() {
        assumeTrue("Только эмулятор", isEmulator())
        FakeHomeAssistant().use { ha ->
            val config = DoorbellConfig(ringVoice = false)
            prepareApp(ha, allTiles(config))
            TestScreen(VoiceAlertsActivity::class.java).use { screen ->
                val activity = screen.activity
                waitFor(10_000, "открыт раздел звука") {
                    onMain { activity.findViewById<View>(android.R.id.content).isShown }
                }
                onMain {
                    assertTrue(activity.window.decorView.findViewWithTag<SeekBar>("voice_volume").isShown)
                    val source = PanelSoundProfiles.ring("deep_door", config)
                    PanelSoundProfiles.save(appContext, source, source.legacy.copy(melody = "file:///does-not-exist/audit.mp3"))
                    PanelAlerts.updateSettings(VoiceAlertSettings(quietStartMin = 0, quietEndMin = 0, volumePercent = 0))
                    assertFalse(PanelAlerts.ring("deep_door", config, preview = true))
                    assertFalse(PanelAlerts.ring("deep_door", config))
                    assertFalse(PanelAlerts.speaking)
                    PanelAlerts.updateSettings(PanelAlerts.settings().copy(volumePercent = 30))
                    assertTrue(PanelAlerts.ring("deep_door", config, preview = true))
                    assertTrue("Недоступный файл заменён встроенным сигналом", PanelAlerts.speaking)
                }
                waitFor(12_000, "встроенная мелодия закончилась") { onMain { !PanelAlerts.speaking } }
            }
        }
    }
}
