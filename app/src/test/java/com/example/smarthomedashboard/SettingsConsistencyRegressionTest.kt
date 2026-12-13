package com.example.smarthomedashboard

import android.content.Context
import android.content.Intent
import android.graphics.RectF
import android.os.Looper
import android.view.View
import android.widget.CompoundButton
import com.example.smarthomedashboard.data.TileEntity
import com.example.smarthomedashboard.data.TileManager
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsConsistencyRegressionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val looper get() = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        PanelAlerts.detach()
        DoorbellHub.actions = null
        GateWatch.reset()
        PanelBusy.resetForTests()
        PanelBusy.onTalkEnd = null
    }

    private fun tile(id: String, config: DoorbellConfig = DoorbellConfig()) =
        TileEntity(id, DoorbellConfig.TYPE, "grid", id, 0, 0, 1, 1, config = config.writeTo("{}"))

    @Test fun recordingDialogExplainsDisabledGlobalEvent() {
        val camera = tile("recording_probe")
        TileManager(context).saveTiles(listOf(camera))
        PanelAlerts.attach(context)
        PanelAlerts.updateSettings(VoiceAlertSettings(enabled = emptySet()))
        val controller = Robolectric.buildActivity(VoiceAlertsActivity::class.java).create()
        try {
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "openSource",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, "recording:${camera.id}"))
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            fun containsHint(view: View): Boolean = when (view) {
                is android.widget.TextView -> view.text.contains("выключено общим переключателем")
                is android.view.ViewGroup -> (0 until view.childCount).any { containsHint(view.getChildAt(it)) }
                else -> false
            }
            assertTrue(containsHint(dialog.window!!.decorView))
            dialog.dismiss()
        } finally { controller.destroy() }
    }

    @Test fun energyHonorsGlobalQuietZeroAndEventSwitchEvenForNightExceptions() {
        PanelAlerts.attach(context)
        val minute = DoorbellHub.minuteOfDay()
        val preferences = VoiceAlertSettings(enabled = setOf(AlertEvent.GRID_LOST), volumePercent = 70, quietPercent = 0,
            quietStartMin = minute, quietEndMin = (minute + 60) % 1440)
        PanelAlerts.updateSettings(preferences)
        assertEquals(0f, preferences.volumeAt(minute))
        PanelAlerts.energy(EnergyConfig(), EnergyEvent.GRID_LOST, "Сеть пропала")
        assertFalse(PanelAlerts.speaking)
        PanelAlerts.updateSettings(preferences.copy(enabled = emptySet(), quietPercent = 40))
        PanelAlerts.energy(EnergyConfig(), EnergyEvent.GRID_LOST, "Сеть пропала")
        assertFalse(PanelAlerts.speaking)
    }

    @Test fun disablingEventRemovesItFromTalkQueueEvenIfReenabledLater() {
        PanelAlerts.attach(context)
        val on = VoiceAlertSettings(enabled = setOf(AlertEvent.INVERTER_FAULT), quietStartMin = 0, quietEndMin = 0)
        PanelAlerts.updateSettings(on)
        val session = Any()
        PanelBusy.talk(session, true)
        PanelAlerts.external(Alert(AlertEvent.INVERTER_FAULT, "Авария инвертора"))
        PanelAlerts.updateSettings(on.copy(enabled = emptySet()))
        PanelAlerts.updateSettings(on)
        PanelBusy.talk(session, false)
        looper.idle()
        assertFalse(PanelAlerts.speaking)
    }

    @Test fun globalZeroMutesBothDoorbellAndItsPreview() {
        PanelAlerts.attach(context)
        PanelAlerts.updateSettings(VoiceAlertSettings(enabled = emptySet(), volumePercent = 0))
        assertFalse(PanelAlerts.ring("demo_door", DoorbellConfig(ringVolume = 65)))
        assertFalse(PanelAlerts.ring("demo_door", DoorbellConfig(ringVolume = 65), preview = true))
        assertFalse(PanelAlerts.speaking)
    }

    @Test fun mutedEnergyEventStillAppearsInJournal() {
        val config = EnergyConfig(alerts = EnergyAlertConfig(rules = mapOf(EnergyEvent.GRID_LOST to EnergyAlertRule(enabled = false))))
        val state = EnergyDemo.state(config, EnergyDemo.scenario("V01"), 0, EnergyMemory(), 0, 0).copy(demo = false)
        val engine = EnergyAlertEngine()
        engine.evaluate(state.copy(grid = state.grid.copy(status = EnergyState.GridStatus.PRESENT)), config, null, null, 0, false)
        val absent = state.copy(grid = state.grid.copy(status = EnergyState.GridStatus.ABSENT))
        val fired = engine.evaluate(absent, config, null, null, 1_000, false)
        assertTrue(fired.any { it.event == EnergyEvent.GRID_LOST && it.journal })
        val rule = PanelSoundProfiles.energy(config, EnergyEvent.GRID_LOST).legacy
        assertFalse(rule.signal || rule.voice)
    }

    @Test fun distinctGateAlarmsHaveIndependentCooldowns() {
        val monitor = PanelAlertMonitor()
        val on = VoiceAlertSettings(enabled = setOf(AlertEvent.GATE_LEFT_OPEN))
        assertNotNull(monitor.external(Alert(AlertEvent.GATE_LEFT_OPEN, "Ворота открыты", "a"), on, 1_000))
        assertNotNull(monitor.external(Alert(AlertEvent.GATE_LEFT_OPEN, "Калитка открыта", "b"), on, 2_000))
        assertNull(monitor.external(Alert(AlertEvent.GATE_LEFT_OPEN, "Ворота открыты", "a"), on, 2_500))
    }

    @Test fun mutedAnnouncementLeavesCooldownAvailable() {
        PanelAlerts.attach(context)
        val enabled = VoiceAlertSettings(enabled = setOf(AlertEvent.RECORDING_STOPPED), volumePercent = 0,
            quietStartMin = 0, quietEndMin = 0)
        PanelAlerts.updateSettings(enabled)
        PanelAlerts.external(Alert(AlertEvent.RECORDING_STOPPED, "Первая неисправность"))
        assertFalse(PanelAlerts.speaking)
        PanelAlerts.updateSettings(enabled.copy(volumePercent = 80))
        val source = PanelSoundProfiles.Source("test", PanelSoundProfiles.Rule(signal = false))
        PanelAlerts.external(Alert(AlertEvent.RECORDING_STOPPED, "Вторая неисправность"), source)
        assertTrue(PanelAlerts.speaking)
    }

    @Test fun savingACameraPreservesAnUnrelatedArchivePinChange() {
        val camera = tile("pin_probe")
        TileManager(context).saveTiles(listOf(camera))
        val device = RecordingDevice(context)
        device.archivePin = RecordingDevice.ArchivePin.OFF
        val activity = Robolectric.buildActivity(DoorbellEditorActivity::class.java,
            Intent(context, DoorbellEditorActivity::class.java).putExtra("tile_id", camera.id)).create().get()
        looper.idle()
        activity.findViewById<View>(android.R.id.content)
            .findViewWithTag<android.widget.EditText>("door_title_input").setText("Уточнённое имя")
        device.archivePin = RecordingDevice.ArchivePin.ALL
        assertTrue(activity.save())
        assertEquals(RecordingDevice.ArchivePin.ALL, device.archivePin)
    }

    @Test fun gatePhoneCanOnlyUseLinkedCameraOrExplicitRecipient() {
        val linked = tile("own", DoorbellConfig(gates = listOf("gate_a")))
        val unrelated = tile("other", DoorbellConfig(gates = listOf("gate_b")))
        GateWatch.tiles = { listOf(linked, unrelated) }
        DoorbellAway.save(context, linked.id, DoorbellAway.Settings())
        DoorbellAway.save(context, unrelated.id, DoorbellAway.Settings(notifyService = "notify.mobile_app_fake"))
        val gate = Gate("gate_a", "Калитка", Gate.Kind.RELAY)
        assertNull(GateWatch.phoneService(context, gate))
        assertEquals("notify.mobile_app_fake", GateWatch.phoneService(context, gate.copy(reminderPhone = "notify.mobile_app_fake")))
    }

    @Test fun guardIsDraftUntilCameraEditorSaves() {
        val entry = tile("camera_probe")
        TileManager(context).saveTiles(listOf(entry))
        val activity = Robolectric.buildActivity(DoorbellEditorActivity::class.java,
            Intent(context, DoorbellEditorActivity::class.java).putExtra("tile_id", entry.id)).create().get()
        looper.idle()
        val guard = activity.findViewById<View>(android.R.id.content)
            .findViewWithTag<CompoundButton>("door_guard_switch")
        assertFalse(DoorbellGuard.settings(context, entry.id).enabled)
        guard.isChecked = true
        assertFalse(DoorbellGuard.settings(context, entry.id).enabled)
        assertTrue(activity.isDirty)
        activity.leave()
        assertFalse(activity.isFinishing)
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        looper.idle()
        assertTrue(activity.isFinishing)
        assertFalse(DoorbellGuard.settings(context, entry.id).enabled)
    }

    @Test fun exportedAndImportedPassWaitsForLocalAssignment() {
        val gate = Gate("gate_a", "Калитка", Gate.Kind.LOCK, autoClose = true, autoCloseHere = true,
            reminderPhone = "notify.mobile_app_fake")
        GateStore.save(context, listOf(gate))
        val backup = ConfigBackup.build(context)
        val exported = GateStore.parse(backup.getString(GateStore.KEY)).single()
        assertTrue(exported.autoClose)
        assertFalse(exported.autoCloseHere)
        assertEquals("", exported.reminderPhone)
        val raw = org.json.JSONArray().put(gate.toJson()).toString()
        ConfigImport.apply(context, JSONObject().put(GateStore.KEY, raw))
        assertFalse(GateStore.load(context).single().autoCloseHere)
    }

    @Test fun audioMigrationPreservesExplicitDisableAndDoesNotReapplyOnUpgrade() {
        val legacy = tile("old-door", DoorbellConfig(ringVoice = false, ringVolume = 0, ringTone = "content://fake/melody"))
        val source = PanelSoundProfiles.ring(legacy.id, DoorbellConfig.from(legacy.config))
        PanelSoundProfiles.migrate(context, listOf(legacy))
        assertFalse(PanelSoundProfiles.get(context, source).voice)
        assertEquals(0, PanelSoundProfiles.get(context, source).maxVolume)
        val replacement = tile(legacy.id, DoorbellConfig())
        PanelSoundProfiles.migrate(context, listOf(replacement))
        val newSource = PanelSoundProfiles.ring(replacement.id, DoorbellConfig())
        assertFalse(PanelSoundProfiles.get(context, newSource).voice)
        assertEquals(0, PanelSoundProfiles.get(context, newSource).maxVolume)
        TileManager(context).saveTiles(listOf(legacy))
        val raw = ConfigBackup.build(context).getString("tiles_json")
        assertFalse(raw.contains("content://fake"))
        assertFalse(raw.contains("ring_voice"))
    }

    @Test fun failedSecondImportWriteRestoresBothPreferenceStores() {
        val tiles = context.getSharedPreferences("tiles_prefs", Context.MODE_PRIVATE)
        val prefs = context.getSharedPreferences("dashboard_prefs", Context.MODE_PRIVATE)
        val oldTiles = """[{"id":"a","type":"value","container":"grid","title":"A","x":0,"y":0,"width":1,"height":1}]"""
        tiles.edit().putString("tiles", oldTiles).commit()
        prefs.edit().putString("temp_unit", "C").commit()
        val original = ConfigImport.writer
        var attempted = 0
        try {
            ConfigImport.writer = { editor -> editor.commit(); ++attempted != 2 }
            val configuration = JSONObject().put("tiles_json", "[]").put("temp_unit", "F")
            val error = assertThrows(ConfigImport.WriteFailure::class.java) { ConfigImport.apply(context, configuration) }
            assertTrue(error.userMessage.contains("восстановлены"))
            assertEquals(4, attempted)
            assertEquals(oldTiles, tiles.getString("tiles", null))
            assertEquals("C", prefs.getString("temp_unit", null))
        } finally { ConfigImport.writer = original }
    }

    @Test fun pendingEntryLightTimerIsRevokedAfterRebind() {
        val calls = mutableListOf<Pair<String, String>>()
        DoorbellHub.attach(context)
        DoorbellHub.actions = object : DoorbellHub.Actions {
            override fun call(domain: String, service: String, entityId: String, data: Map<String, Any>,
                onResult: (ServiceCommandResult) -> Unit): Boolean {
                calls += service to entityId
                onResult(ServiceCommandResult.ACKNOWLEDGED)
                return true
            }
            override fun prepareForRing() = Unit
            override fun tileBounds(tileId: String): RectF? = null
        }
        val before = DoorbellConfig(light = "light.synthetic_a", autoLight = true, lightOffMinutes = 1)
        val changed = before.copy(light = "light.synthetic_b", autoLight = false, lightOffMinutes = 0)
        val values = mutableMapOf(DoorbellConfig.SUN to "below_horizon", before.light to "off", changed.light to "on")
        fun state(config: DoorbellConfig) = DoorbellHub.onState(listOf(tile("entrance", config)),
            BatteryReadings(HaSession(true, true), values::get, { false }, { null }))
        state(before)
        val auto = DoorbellHub::class.java.getDeclaredMethod("autoLight", String::class.java, DoorbellConfig::class.java)
        auto.isAccessible = true
        auto.invoke(DoorbellHub, "entrance", before)
        values[before.light] = "on"
        state(before)
        state(changed)
        looper.idleFor(Duration.ofMillis(DoorbellRingWindow.RING_MS + before.lightOffMinutes * 60_000L + 10))
        assertEquals(listOf("turn_on" to before.light), calls)
    }
}
