package com.example.smarthomedashboard

import android.content.Context
import android.content.SharedPreferences
import com.example.smarthomedashboard.data.TileEntity

/**
 * Голосовые уведомления панели (решение владельца 06.11.2026, docs/voice-alerts.md): планшет произносит
 * короткую фразу после мягкого сигнала. Здесь — события, настройки и монитор (чистая логика без Android
 * и времени); голос — [VoiceAnnouncer], связка с данными панели — [PanelAlerts].
 */
internal enum class AlertEvent(
    val key: String,
    val title: String,
    val defaultOn: Boolean,
    /** Одно и то же событие не повторяется чаще: защита от «болтовни». */
    val cooldownMs: Long
) {
    GRID_LOST("grid_lost", "Сеть 220 В пропала", true, 3 * 60_000L),
    GRID_RESTORED("grid_restored", "Сеть 220 В появилась", true, 3 * 60_000L),
    DOORBELL_RING("doorbell_ring", "Звонок в калитку", true, 10_000L),
    DOORBELL_OFFLINE("doorbell_offline", "Домофон не на связи", true, 10 * 60_000L),
    RECORDING_STOPPED("recording_stopped", "Проблемы записи с камер (нет места, нет карты)", true, 10 * 60_000L),
    BATTERY_LOW("battery_low", "Низкий заряд АКБ", false, 30 * 60_000L),
    INVERTER_OVERLOAD("inverter_overload", "Перегрузка инвертора", false, 5 * 60_000L),
    INVERTER_FAULT("inverter_fault", "Авария инвертора", false, 5 * 60_000L),
    GATE_LEFT_OPEN("gate_left_open", "Калитку или ворота оставили открытыми", true, 60_000L);

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key }
    }
}

/** Что произнести: событие и текст фразы. */
internal data class Alert(val event: AlertEvent, val phrase: String, val source: String = "")

/**
 * Настройки голоса — отдельно на каждом планшете (`dashboard_prefs`, в экспорт не входят: у родителей и у владельца
 * они разные). Громкость — доля от максимума, независимо от системной громкости.
 */
internal data class VoiceAlertSettings(
    val enabled: Set<AlertEvent> = AlertEvent.entries.filter { it.defaultOn }.toSet(),
    val volumePercent: Int = 70,
    val quietStartMin: Int = 23 * 60,
    val quietEndMin: Int = 7 * 60,
    /** Громкость в тихие часы — доля от обычной. */
    val quietPercent: Int = 20,
    /** Порог «низкий заряд АКБ», %. */
    val batteryLowPercent: Int = 20
) {
    fun isQuiet(minuteOfDay: Int): Boolean = when {
        quietStartMin == quietEndMin -> false
        quietStartMin < quietEndMin -> minuteOfDay in quietStartMin until quietEndMin
        else -> minuteOfDay >= quietStartMin || minuteOfDay < quietEndMin
    }

    /** Итоговая громкость 0..1 с учётом тихих часов. */
    fun volumeAt(minuteOfDay: Int, maxVolume: Int = 100): Float {
        val base = minOf(volumePercent, maxVolume).coerceIn(0, 100) / 100f
        return if (isQuiet(minuteOfDay)) base * quietPercent.coerceIn(0, 100) / 100f else base
    }

    fun batteryIsLow(soc: Double, wasLow: Boolean) = batteryIsLow(soc, batteryLowPercent, wasLow)

    fun save(prefs: SharedPreferences) = prefs.edit().apply {
        AlertEvent.entries.forEach { putBoolean(KEY_EVENT + it.key, it in enabled) }
        putInt(KEY_VOLUME, volumePercent)
        putInt(KEY_QUIET_START, quietStartMin)
        putInt(KEY_QUIET_END, quietEndMin)
        putInt(KEY_QUIET_PERCENT, quietPercent)
        putInt(KEY_BATTERY_LOW, batteryLowPercent)
    }.apply()

    companion object {
        const val PREFS = "dashboard_prefs"
        private const val BATTERY_RECOVERY_MARGIN = 5
        fun batteryIsLow(soc: Double, threshold: Int, wasLow: Boolean): Boolean =
            soc < threshold + if (wasLow) BATTERY_RECOVERY_MARGIN else 0
        private const val KEY_EVENT = "voice_alert_"
        private const val KEY_VOLUME = "voice_volume"
        private const val KEY_QUIET_START = "voice_quiet_start"
        private const val KEY_QUIET_END = "voice_quiet_end"
        private const val KEY_QUIET_PERCENT = "voice_quiet_percent"
        private const val KEY_BATTERY_LOW = "voice_battery_low"

        fun load(prefs: SharedPreferences): VoiceAlertSettings {
            val d = VoiceAlertSettings()
            fun int(key: String, default: Int, range: IntRange) = prefs.getInt(key, default).takeIf { it in range } ?: default
            return VoiceAlertSettings(
                enabled = AlertEvent.entries.filter { prefs.getBoolean(KEY_EVENT + it.key, it.defaultOn) }.toSet(),
                volumePercent = int(KEY_VOLUME, d.volumePercent, 0..100),
                quietStartMin = int(KEY_QUIET_START, d.quietStartMin, 0 until 24 * 60),
                quietEndMin = int(KEY_QUIET_END, d.quietEndMin, 0 until 24 * 60),
                quietPercent = int(KEY_QUIET_PERCENT, d.quietPercent, 0..100),
                batteryLowPercent = int(KEY_BATTERY_LOW, d.batteryLowPercent, 1..90)
            )
        }

        fun load(context: Context) = load(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

        fun minuteText(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

        /** «23:00» → минуты дня; неверный ввод — null. */
        fun parseMinute(text: String): Int? {
            val m = Regex("""^\s*(\d{1,2})[:.\s](\d{2})\s*$""").find(text) ?: return Regex("""^\s*(\d{1,2})\s*$""").find(text)
                ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..23 }?.let { it * 60 }
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            return if (h in 0..23 && min in 0..59) h * 60 + min else null
        }
    }
}

/**
 * Решает, что произнести, по данным панели. Без Android и часов: время передаёт вызывающий.
 *
 * - Сеть 220 В («Сеть · Вход»): состояние подтверждается тем же [PowerStateTracker], что и цвет плитки (1,8 с),
 *   поэтому короткие провалы молчат. Первое подтверждённое состояние после запуска — только запоминается.
 *   Потеря связи с HA не считается ни пропажей, ни появлением сети: решает следующее достоверное состояние.
 * - АКБ: ниже порога — один раз; снова — только после подъёма на 5% выше порога.
 * - Инвертор: подтверждённая авария / перегруз ([InverterLookTracker]); снова — после возврата в норму.
 * - Повтор одного события не чаще [AlertEvent.cooldownMs].
 */
internal class PanelAlertMonitor {
    private val gridTrackers = mutableMapOf<String, PowerStateTracker>()
    private val gridPresent = mutableMapOf<String, Boolean>()
    private val batteryArmed = mutableMapOf<String, Boolean>()
    private val inverterTrackers = mutableMapOf<String, InverterLookTracker>()
    private val inverterState = mutableMapOf<String, InverterModel.Look>()
    private val lastSpoken = object : LinkedHashMap<Pair<AlertEvent, String>, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<AlertEvent, String>, Long>?) = size > 256
    }

    /** Время следующей проверки подтверждения (ожидается смена состояния); null — ждать нечего. */
    var nextCheckAt: Long? = null
        private set

    fun evaluate(tiles: List<TileEntity>, readings: BatteryReadings, settings: VoiceAlertSettings, now: Long,
                 accept: (Alert) -> Boolean = { allow(it, settings, now) }): List<Alert> {
        val out = mutableListOf<Alert>()
        var next: Long? = null
        val ids = HashSet<String>()
        tiles.forEach { tile ->
            ids += tile.id
            when (tile.type) {
                PowerModernConfig.TYPE -> grid(tile, readings, now, out)?.let { next = minOf(next ?: it, it) }
                BatteryModernConfig.TYPE -> battery(tile, readings, settings, out)
                InverterModernConfig.TYPE -> inverter(tile, readings, now, out)?.let { next = minOf(next ?: it, it) }
            }
        }
        // Удалённые плитки не держат состояние.
        listOf(gridTrackers, gridPresent, batteryArmed, inverterTrackers, inverterState).forEach { it.keys.retainAll(ids) }
        nextCheckAt = next
        return out.filter(accept)
    }

    /** Энергетические события старых и новых плиток делят ключ, независимые проходы — каждый свой. */
    fun cooldown(event: AlertEvent, now: Long, source: String = ""): Boolean {
        val key = event to source
        val last = lastSpoken[key]
        if (last != null && now - last < event.cooldownMs) return false
        lastSpoken.remove(key)
        lastSpoken[key] = now
        return true
    }

    fun external(alert: Alert, settings: VoiceAlertSettings, now: Long): Alert? = alert.takeIf { allow(it, settings, now) }

    private fun allow(alert: Alert, settings: VoiceAlertSettings, now: Long) =
        alert.event in settings.enabled && settings.volumePercent > 0 && cooldown(alert.event, now, alert.source)

    private fun grid(tile: TileEntity, readings: BatteryReadings, now: Long, out: MutableList<Alert>): Long? {
        val config = PowerModernConfig.from(tile.config)
        if (config.profile != PowerModernConfig.PROFILE_GRID) return null
        val reading = readings.of(config.row(PowerModernConfig.ROLE_VOLTAGE))
        val voltage = if (readings.status == null) (reading as? BatteryReading.Value)?.number else null
        // Нет достоверных данных (связь с HA, датчик): состояние сети неизвестно — молчим и не сбрасываем прежнее.
        if (voltage == null) return null
        val tracker = gridTrackers.getOrPut(tile.id) { PowerStateTracker() }
        val confirmed = tracker.update(voltage, config, now)
        val rule = confirmed?.let { config.rules.getOrNull(it) }
        val present = when {
            confirmed == null -> null
            rule == null -> voltage >= GRID_PRESENT_V
            (rule.to ?: Double.MAX_VALUE) < GRID_LOST_V -> false
            rule.from >= GRID_PRESENT_V -> true
            else -> null
        }
        if (present != null) {
            val before = gridPresent.put(tile.id, present)
            if (before != null && before != present) {
                out += if (present) Alert(AlertEvent.GRID_RESTORED, "Сеть появилась") else Alert(AlertEvent.GRID_LOST, "Сеть пропала")
            }
        }
        return tracker.nextCheckAt
    }

    private fun battery(tile: TileEntity, readings: BatteryReadings, settings: VoiceAlertSettings, out: MutableList<Alert>) {
        if (readings.status != null) return
        val config = BatteryModernConfig.from(tile.config)
        val soc = (readings.of(config.row(BatteryModernConfig.ROLE_SOC)) as? BatteryReading.Value)?.number ?: return
        val armed = batteryArmed[tile.id] ?: !settings.batteryIsLow(soc, wasLow = false)
        when {
            armed && settings.batteryIsLow(soc, wasLow = false) -> {
                batteryArmed[tile.id] = false
                out += Alert(AlertEvent.BATTERY_LOW, "Низкий заряд аккумулятора: ${soc.toInt()} процентов")
            }
            !armed && !settings.batteryIsLow(soc, wasLow = true) -> batteryArmed[tile.id] = true
            else -> batteryArmed[tile.id] = armed
        }
    }

    private fun inverter(tile: TileEntity, readings: BatteryReadings, now: Long, out: MutableList<Alert>): Long? {
        val config = InverterModernConfig.from(tile.config)
        val snapshot = InverterModel.snapshot(config, readings)
        val tracker = inverterTrackers.getOrPut(tile.id) { InverterLookTracker() }
        val look = tracker.update(snapshot.look, now)
        if (look == InverterModel.Look.NO_DATA) return tracker.nextCheckAt
        val before = inverterState.put(tile.id, look)
        if (before != null && before != look) {
            val overloaded = snapshot.loadPercent?.let { it >= config.overloadPercent } == true
            when {
                look == InverterModel.Look.FAULT -> out += Alert(AlertEvent.INVERTER_FAULT, "Авария инвертора")
                look == InverterModel.Look.WARNING && overloaded && before != InverterModel.Look.FAULT ->
                    out += Alert(AlertEvent.INVERTER_OVERLOAD, "Перегрузка инвертора")
            }
        }
        return tracker.nextCheckAt
    }

    companion object {
        /** Подтверждённое правило целиком ниже — сети нет. */
        const val GRID_LOST_V = 100.0
        /** Подтверждённое правило целиком выше — сеть есть. Между ними — состояние не меняется. */
        const val GRID_PRESENT_V = 150.0
    }
}

/**
 * Связка: состояние HA панели → [PanelAlertMonitor] → [VoiceAnnouncer]. Один экземпляр на процесс; работает,
 * пока жив [MainViewModel] — в том числе когда открыты настройки или редактор (иначе тревога пропала бы).
 * Плитки читаются из хранилища (кэш по версии), поэтому событие с плитки на другой странице тоже звучит.
 */
internal object PanelAlerts {
    private var app: Context? = null
    private var announcer: VoiceAnnouncer? = null
    private var monitor = PanelAlertMonitor()
    private var tiles: com.example.smarthomedashboard.data.TileManager? = null
    private var settings: VoiceAlertSettings? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private const val HELD_MAX = 8
    private const val HELD_CHECK_MS = 16 * 60_000L
    private var lastReadings: BatteryReadings? = null
    private val recheck = Runnable { lastReadings?.let(::evaluate) }
    /** Синтез речи запускается после старта панели, не мешая её первой отрисовке. */
    private const val WARM_UP_DELAY_MS = 5_000L

    /** Отключение на время тестов и для экранов без панели. */
    @Volatile internal var enabled = true

    /** Панель, которая сейчас подключена; null — подключил экран без панели (редактор). */
    private var owner: Any? = null

    /**
     * [owner] — панель (её ViewModel). Новая панель может появиться раньше, чем уничтожена прежняя («Назад» в режиме
     * «главный экран»): тогда она становится владельцем, а прежняя, уходя, чужого не отключает (аудит 25.11.2026, BUG-01).
     */
    fun attach(context: Context, owner: Any? = null) {
        if (owner != null) this.owner = owner
        if (app != null) return
        app = context.applicationContext
        tiles = com.example.smarthomedashboard.data.TileManager(context.applicationContext).also {
            PanelSoundProfiles.migrate(context, it.loadTiles())
        }
        DoorbellHub.attach(context)
        // Синтез речи — заранее, а не при первом событии: его запуск занимает секунды, и первая фраза после старта
        // панели («Сеть пропала») иначе могла не дождаться его и прозвучать одним сигналом.
        main.postDelayed(warmUp, WARM_UP_DELAY_MS)
    }

    private val warmUp = Runnable { if (app != null && enabled && !SafeStart.active && settings().enabled.isNotEmpty()) announcer()?.warmUp() }

    /** Что с синтезом речи — для экрана настроек голоса. */
    fun voiceStatus(): String = announcer?.status ?: "Синтез речи ещё не запускался"

    fun settings(): VoiceAlertSettings = settings ?: app?.let { VoiceAlertSettings.load(it) }?.also { settings = it } ?: VoiceAlertSettings()

    fun updateSettings(value: VoiceAlertSettings) {
        val context = app ?: return
        value.save(context.getSharedPreferences(VoiceAlertSettings.PREFS, Context.MODE_PRIVATE))
        settings = value
        soundSettingsChanged()
    }

    /** Новое состояние HA. Главный поток. */
    /**
     * Когда пересчитывать: состояния и сессия HA плюс атрибуты сущностей домофона ([DoorbellHub.attributeIds]).
     * Атрибуты остальных сущностей не участвуют — их частые изменения не будят проверку. Сравнение атрибутов —
     * по экземпляру: панель создаёт новый объект только для изменившейся сущности.
     */
    fun stateKey(model: MainUiState): Any =
        Triple(model.singleStates, model.haSession, DoorbellHub.attributeIds.map { model.entityAttributes[it] })

    fun onState(model: MainUiState) {
        if (app == null || !enabled) return
        evaluate(BatteryReadings.from(model))
    }

    private fun evaluate(readings: BatteryReadings) {
        lastReadings = readings
        val list = tiles?.getAllTiles() ?: return
        val now = android.os.SystemClock.uptimeMillis()
        monitor.evaluate(list, readings, settings(), now, accept = { true }).forEach { external(it) }
        main.removeCallbacks(recheck)
        monitor.nextCheckAt?.let { main.postDelayed(recheck, (it - now).coerceAtLeast(0) + 20) }
        // Домофон: звонок, связь, калитка — свои правила звука (мелодия плитки, без общего кулдауна звонка).
        DoorbellHub.onState(list, readings)
    }

    fun external(alert: Alert, source: PanelSoundProfiles.Source? = null) {
        submit(alert.event, alert.source, alert.phrase, listOfNotNull(source))
    }

    fun energy(config: EnergyConfig, event: EnergyEvent, phrase: String) {
        if (SafeStart.active) return
        submit(EnergyAlertEngine.shared(event), "", phrase, listOf(PanelSoundProfiles.energy(config, event)))
    }

    fun recording(phrase: String, sources: List<PanelSoundProfiles.Source>, sourceId: String) {
        if (sources.isEmpty()) return
        submit(AlertEvent.RECORDING_STOPPED, sourceId, phrase, sources)
    }

    /** Предпросмотр и живой звонок разрешаются одной политикой. Живой повтор заменяет старый звонок. */
    fun ring(tileId: String, config: DoorbellConfig, preview: Boolean = false): Boolean = submit(
        AlertEvent.DOORBELL_RING, tileId, DoorbellHub.RING_PHRASE, listOf(PanelSoundProfiles.ring(tileId, config)),
        tag = if (preview) "doorbell_preview" else DoorbellHub.ringTag(tileId), ring = true)

    private fun submit(event: AlertEvent?, sourceId: String, phrase: String, sources: List<PanelSoundProfiles.Source>,
                       tag: String = "", ring: Boolean = false): Boolean {
        val context = app ?: return false
        fun resolve(): VoiceAnnouncer.Sound? {
            if (!enabled || (!ring && event != null && event !in settings().enabled)) return null
            val settings = settings()
            val minute = DoorbellHub.minuteOfDay()
            val rules = if (sources.isEmpty()) listOf(PanelSoundProfiles.Rule()) else sources.map { PanelSoundProfiles.get(context, it) }
            val audible = rules.filter { it.volume(settings, minute) > 0f }
            val signal = audible.firstOrNull { it.signal }
            val text = phrase.takeIf { it.isNotBlank() && audible.any { rule -> rule.voice } && (!ring || event in settings.enabled) }
            if (signal == null && text == null) return null
            val builtIn = VoiceAnnouncer.resource(context, if (ring) R.raw.doorbell_ding_dong else R.raw.alert_chime)
            val custom = signal?.melody?.takeIf { it.isNotBlank() }?.let(android.net.Uri::parse)
            return VoiceAnnouncer.Sound(text, if (signal != null) custom ?: builtIn else null,
                audible.maxOf { it.volume(settings, minute) }, tag, fallbackTone = builtIn.takeIf { custom != null })
        }
        if (resolve() == null) return false
        val pending = VoiceAnnouncer.Sound(null, null, 0f, tag, resolve = ::resolve, begin = {
            event == null || ring || monitor.cooldown(event, android.os.SystemClock.uptimeMillis(), sourceId)
        })
        if (!ring && PanelBusy.talking) {
            if (held.size >= HELD_MAX) held.removeFirst()
            held.addLast(pending)
            PanelBusy.onTalkEnd = { main.post(sayHeld) }
            main.removeCallbacks(sayHeld)
            main.postDelayed(sayHeld, HELD_CHECK_MS)
        } else enqueue(pending)
        return true
    }

    private fun enqueue(sound: VoiceAnnouncer.Sound) {
        val voice = announcer() ?: return
        if (sound.tag.isNotEmpty()) voice.cancel(sound.tag)
        voice.speak(sound)
    }

    private val held = ArrayDeque<VoiceAnnouncer.Sound>()
    private val sayHeld = Runnable {
        if (!PanelBusy.talking) while (true) enqueue(held.removeFirstOrNull() ?: break)
    }

    fun soundSettingsChanged() {
        held.removeAll { it.resolved() == null }
        announcer?.recheck()
    }

    /** Проверка из настроек: сигнал и фраза на заданной громкости. */
    fun preview(phrase: String, volume: Float) {
        val context = app ?: return
        val voice = announcer ?: VoiceAnnouncer(context).also { announcer = it }
        voice.cancel("preview")
        if (volume <= 0f) return
        voice.speak(VoiceAnnouncer.Sound(phrase, VoiceAnnouncer.resource(context, R.raw.alert_chime), volume, "preview"))
    }

    fun announcer(): VoiceAnnouncer? = app?.let { announcer ?: VoiceAnnouncer(it).also { v -> announcer = v } }

    fun cancel(tag: String) = announcer?.cancel(tag)

    /** Сейчас звучит сигнал или фраза (окно звонка включает звук видео после них). */
    val speaking get() = announcer?.busy == true

    /** ViewModel очищен (панель закрыта): голос освобождается. [owner] — кто уходит; сменившуюся панель не трогает. */
    fun detach(owner: Any? = null) {
        if (owner != null && this.owner != null && this.owner !== owner) return
        this.owner = null
        main.removeCallbacks(recheck)
        main.removeCallbacks(warmUp)
        main.removeCallbacks(sayHeld)
        held.clear()
        DoorbellHub.detach()
        announcer?.release()
        announcer = null
        app = null
        tiles = null
        settings = null
        monitor = PanelAlertMonitor()
        lastReadings = null
    }
}
