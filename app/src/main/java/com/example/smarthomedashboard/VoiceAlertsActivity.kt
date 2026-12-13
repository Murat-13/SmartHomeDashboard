package com.example.smarthomedashboard

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.example.smarthomedashboard.data.TileManager
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * «Голосовые уведомления» (docs/voice-alerts.md): какие события произносить, громкость (независимо от системной,
 * с прослушиванием при движении ползунка), тихие часы и доля громкости в них, порог низкого заряда АКБ.
 * Настройки этого планшета; изменения применяются сразу (как остальные настройки экрана).
 */
class VoiceAlertsActivity : PinProtectedActivity() {
    private var current = VoiceAlertSettings()
    private lateinit var ttsStatus: TextView
    private var toneTarget: String? = null
    private var pendingSource: String? = null
    private var ruleDialog: AlertDialog? = null
    private val pickTone = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = toneTarget
        toneTarget = null
        if (uri == null || target == null) return@registerForActivityResult
        pickedTone = target to uri
        if (isPinAccessAllowed()) onPinAccessGranted()
    }

    private var pickedTone: Pair<String, android.net.Uri>? = null

    private fun savePickedTone(target: String, uri: android.net.Uri) {
        val tile = TileManager(this).loadTiles().firstOrNull { it.id == target && it.type == DoorbellConfig.TYPE }
            ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            Toast.makeText(this, "Планшет не может сохранить доступ к файлу мелодии", Toast.LENGTH_LONG).show()
            return
        }
        val config = DoorbellConfig.from(tile.config)
        val source = PanelSoundProfiles.ring(tile.id, config)
        PanelSoundProfiles.save(this, source, PanelSoundProfiles.get(this, source).copy(melody = uri.toString()))
        editRing(tile.id, config, tile.title)
    }
    /** Состояние синтеза меняется само (запуск, ошибка фразы) — строка обновляется, пока экран открыт. */
    private val statusTick = object : Runnable {
        override fun run() {
            ttsStatus.text = PanelAlerts.voiceStatus()
            ttsStatus.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PanelAlerts.attach(applicationContext)
        current = PanelAlerts.settings()
        toneTarget = savedInstanceState?.getString("sound_tone_target")
        setContentView(SettingsHub.screen(this, "voice", build()))
        pendingSource = if (savedInstanceState == null) intent.getStringExtra(EXTRA_SOURCE) else savedInstanceState.getString(EXTRA_SOURCE)
        PanelAlerts.announcer()?.warmUp()
    }

    override fun onResume() {
        super.onResume()
        val live = PanelAlerts.settings()
        if (current != live) {
            current = live
            setContentView(SettingsHub.screen(this, "voice", build()))
        }
        statusTick.run()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("sound_tone_target", toneTarget)
        outState.putString(EXTRA_SOURCE, pendingSource)
    }

    override fun onPinAccessGranted() {
        pickedTone?.let { (target, uri) -> pickedTone = null; savePickedTone(target, uri) }
        pendingSource?.let { source -> pendingSource = null; openSource(source) }
    }

    override fun onPause() {
        ttsStatus.removeCallbacks(statusTick)
        ruleDialog?.dismiss()
        super.onPause()
    }

    private fun build(): android.view.View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(ModernUi.secondary(this, "Звуки и голосовые оповещения этого планшета. Изменения применяются сразу."))

        val volumeLabel = ModernUi.body(this, "")
        val volume = slider(current.volumePercent, "voice_volume", volumeLabel, { "Общая громкость: $it%" }) { value ->
            change { it.copy(volumePercent = value) }
            PanelAlerts.preview("Сеть появилась", current.volumeAt(DoorbellHub.minuteOfDay()))
        }
        ttsStatus = ModernUi.caption(this, PanelAlerts.voiceStatus()).apply { tag = "voice_tts_status" }
        column.addView(gap()); column.addView(section("Громкость", volumeLabel, volume,
            ModernUi.caption(this, "0% выключает все оповещения на планшете. Отпустите ползунок, чтобы услышать пример."), ttsStatus))

        val start = ModernUi.input(this, VoiceAlertSettings.minuteText(current.quietStartMin), "23:00").apply { tag = "voice_quiet_start" }
        val end = ModernUi.input(this, VoiceAlertSettings.minuteText(current.quietEndMin), "07:00").apply { tag = "voice_quiet_end" }
        val quietStatus = ModernUi.caption(this, "")
        fun applyQuiet() {
            val s = VoiceAlertSettings.parseMinute(start.text.toString())
            val e = VoiceAlertSettings.parseMinute(end.text.toString())
            if (s == null || e == null) { quietStatus.text = "Время в формате ЧЧ:ММ, например 23:00"; return }
            quietStatus.text = if (s == e) "Тихие часы выключены (начало = конец)" else
                "Тихие часы: ${VoiceAlertSettings.minuteText(s)}–${VoiceAlertSettings.minuteText(e)}"
            change { it.copy(quietStartMin = s, quietEndMin = e) }
        }
        listOf(start, end).forEach { field ->
            field.setOnFocusChangeListener { _, focused -> if (!focused) applyQuiet() }
            field.setOnEditorActionListener { _, _, _ -> applyQuiet(); false }
        }
        val quietLabel = ModernUi.body(this, "")
        val quiet = slider(current.quietPercent, "voice_quiet_percent", quietLabel, { "Громкость в тихие часы: $it% от обычной" }) { value ->
            change { it.copy(quietPercent = value) }
            PanelAlerts.preview("Сеть появилась", current.volumePercent / 100f * value / 100f)
        }
        column.addView(gap()); column.addView(section("Тихие часы", ModernUi.body(this, "Начало"), start, ModernUi.body(this, "Конец"), end,
            quietStatus, quietLabel, quiet, ModernUi.caption(this, "При 0% планшет молчит даже для событий, разрешённых ночью.")))

        val lowLabel = ModernUi.body(this, "")
        val low = slider(current.batteryLowPercent, "voice_battery_low", lowLabel, { "Низкий заряд АКБ — ниже ${it.coerceAtLeast(1)}%" },
            max = 90) { value -> change { it.copy(batteryLowPercent = value.coerceAtLeast(1)) } }
        val tiles = TileManager(this).loadTiles().sortedByDescending { it.enabled }
        val energyTiles = tiles.filter { it.type == EnergyConfig.TYPE }.distinctBy { EnergyConfig.from(it.config).systemId }
        val doorbells = tiles.filter { it.type == DoorbellConfig.TYPE }
        val cameras = tiles.filter { DoorbellConfig.isVideo(it.type) }
        column.addView(gap()); column.addView(section("Энергетика", *(
            listOf(AlertEvent.GRID_LOST, AlertEvent.GRID_RESTORED, AlertEvent.BATTERY_LOW, AlertEvent.INVERTER_OVERLOAD, AlertEvent.INVERTER_FAULT).map { eventSwitch(it) } +
                listOf(lowLabel, low) + energyTiles.map { tile ->
                    ModernUi.secondaryButton(this, "Энергоцентр · ${tile.title}") { editEnergy(EnergyConfig.from(tile.config), tile.title) }
                }).toTypedArray()))
        column.addView(gap()); column.addView(section("Домофон", *(
            listOf(eventSwitch(AlertEvent.DOORBELL_RING, "Голос после звонка на всех домофонах"), eventSwitch(AlertEvent.DOORBELL_OFFLINE)) +
                doorbells.map { tile -> ModernUi.secondaryButton(this, tile.title) { editDoorbell(tile.id, DoorbellConfig.from(tile.config), tile.title) } }
            ).toTypedArray()))
        column.addView(gap()); column.addView(section("Запись и носитель", *(
            listOf(eventSwitch(AlertEvent.RECORDING_STOPPED)) + cameras.map { tile ->
                ModernUi.secondaryButton(this, tile.title) { editRule(tile.title, PanelSoundProfiles.recording(tile.id, RecordingConfig.from(tile.config)), AlertEvent.RECORDING_STOPPED) }
            }).toTypedArray()))
        column.addView(gap()); column.addView(section("Калитки и ворота", eventSwitch(AlertEvent.GATE_LEFT_OPEN)))
        return column
    }

    private fun eventSwitch(event: AlertEvent, title: String = event.title): View =
        ModernUi.switch(this, title, event in current.enabled) { on ->
            change { it.copy(enabled = if (on) it.enabled + event else it.enabled - event) }
        }.apply { tag = "voice_event_${event.key}" }

    private fun openSource(key: String) {
        if (isFinishing || isDestroyed) return
        val tiles = TileManager(this).loadTiles()
        when (key.substringBefore(':')) {
            "energy" -> tiles.firstOrNull { it.type == EnergyConfig.TYPE && EnergyConfig.from(it.config).systemId == key.substringAfter(':') }
                ?.let { editEnergy(EnergyConfig.from(it.config), it.title) }
            "ring" -> tiles.firstOrNull { it.type == DoorbellConfig.TYPE && it.id == key.substringAfter(':') }
                ?.let { editDoorbell(it.id, DoorbellConfig.from(it.config), it.title) }
            "recording" -> tiles.firstOrNull { DoorbellConfig.isVideo(it.type) && it.id == key.substringAfter(':') }
                ?.let { editRule(it.title, PanelSoundProfiles.recording(it.id, RecordingConfig.from(it.config)), AlertEvent.RECORDING_STOPPED) }
        }
    }

    private fun editEnergy(config: EnergyConfig, title: String) {
        val events = EnergyEvent.entries.filter { it != EnergyEvent.AUTOMATION }
        ruleDialog = AlertDialog.Builder(this).setTitle(title).setItems(events.map { it.title }.toTypedArray()) { _, i ->
            val event = events[i]
            editRule(event.title, PanelSoundProfiles.energy(config, event), EnergyAlertEngine.shared(event))
        }.setNegativeButton("Закрыть", null).show()
    }

    private fun editDoorbell(id: String, config: DoorbellConfig, title: String) {
        ruleDialog = AlertDialog.Builder(this).setTitle(title).setItems(arrayOf("Звонок", "Потеря связи")) { _, i ->
            if (i == 0) editRing(id, config, title)
            else editRule("$title · потеря связи", PanelSoundProfiles.offline(id, config), AlertEvent.DOORBELL_OFFLINE)
        }.setNegativeButton("Закрыть", null).show()
    }

    private fun editRing(id: String, config: DoorbellConfig, title: String) {
        val source = PanelSoundProfiles.ring(id, config)
        editRule("$title · звонок", source, AlertEvent.DOORBELL_RING) { body, close ->
            fun updateToneLabel(label: TextView) {
                val melody = PanelSoundProfiles.get(this, source).melody
                label.text = if (melody.isBlank()) "Мелодия · встроенная" else "Мелодия · выбранный файл"
            }
            val label = ModernUi.body(this, "").also(::updateToneLabel)
            body.addView(label)
            body.addView(ModernUi.secondaryButton(this, "Встроенная мелодия") {
                if (requireAdmin()) {
                    PanelSoundProfiles.save(this, source, PanelSoundProfiles.get(this, source).copy(melody = ""))
                    updateToneLabel(label)
                }
            })
            body.addView(ModernUi.secondaryButton(this, "Выбрать файл…") {
                if (requireAdmin()) { toneTarget = id; close(); pickTone.launch(arrayOf("audio/*")) }
            })
            val volume = ModernUi.body(this, "")
            body.addView(volume)
            body.addView(slider(PanelSoundProfiles.get(this, source).maxVolume, "sound_ring_limit", volume, { "Предел громкости звонка $it%" }) { level ->
                if (requireAdmin()) PanelSoundProfiles.save(this, source, PanelSoundProfiles.get(this, source).copy(maxVolume = level))
            })
            body.addView(ModernUi.secondaryButton(this, "Проверить звонок") {
                if (!PanelAlerts.ring(id, config, preview = true)) {
                    Toast.makeText(this, "Сейчас звонок без звука по настройкам панели", Toast.LENGTH_SHORT).show()
                }
            })
        }
    }

    private fun editRule(title: String, source: PanelSoundProfiles.Source, event: AlertEvent? = null,
                         extra: ((LinearLayout, () -> Unit) -> Unit)? = null) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.modern_space_l)
            setPadding(pad, pad, pad, pad)
        }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Готово", null).create()
        val rule = PanelSoundProfiles.get(this, source)
        val allowed = event == null || event in current.enabled
        fun save(change: (PanelSoundProfiles.Rule) -> PanelSoundProfiles.Rule) {
            if (requireAdmin()) PanelSoundProfiles.save(this, source, change(PanelSoundProfiles.get(this, source)))
        }
        if (!allowed) body.addView(ModernUi.caption(this, if (event == AlertEvent.DOORBELL_RING)
            "Общий голос после звонка выключен." else "Событие выключено общим переключателем на этом экране."))
        body.addView(ModernUi.switch(this, "Сигнал", rule.signal) { on -> save { it.copy(signal = on) } })
        body.addView(ModernUi.switch(this, "Голос", rule.voice) { on -> save { it.copy(voice = on) } })
        body.addView(ModernUi.switch(this, "Разрешить в тихие часы", rule.quiet) { on -> save { it.copy(quiet = on) } })
        extra?.invoke(body, dialog::dismiss)
        ruleDialog = dialog
        dialog.setOnDismissListener {
            if (ruleDialog === dialog) ruleDialog = null
            PanelAlerts.cancel("doorbell_preview")
        }
        dialog.show()
    }

    private fun change(update: (VoiceAlertSettings) -> VoiceAlertSettings) {
        if (!requireAdmin()) return
        val live = PanelAlerts.settings()
        current = update(live)
        if (current != live) PanelAlerts.updateSettings(current)
    }

    private fun section(title: String, vararg children: android.view.View) = ModernUi.section(this, title, *children)

    private fun gap() = android.view.View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, resources.getDimensionPixelSize(R.dimen.modern_space_m))
    }

    /** Подпись обновляется при движении; значение применяется при отпускании (тогда же — прослушивание). */
    private fun slider(value: Int, tag: String, label: TextView, text: (Int) -> String, max: Int = 100,
                       onRelease: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max
        progress = value
        this.tag = tag
        minimumHeight = resources.getDimensionPixelSize(R.dimen.modern_touch_target)
        progressTintList = ContextCompat.getColorStateList(this@VoiceAlertsActivity, R.color.modern_accent)
        thumbTintList = progressTintList
        label.text = text(value)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) { label.text = text(progress) }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) = onRelease(seekBar.progress)
        })
    }
    companion object {
        private const val EXTRA_SOURCE = "sound_profile_source"

        internal fun open(context: Context, source: String) {
            context.startActivity(Intent(context, VoiceAlertsActivity::class.java).putExtra(EXTRA_SOURCE, source))
        }
    }
}
