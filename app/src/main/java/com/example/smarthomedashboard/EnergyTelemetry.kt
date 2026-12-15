package com.example.smarthomedashboard

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Откуда «Энергоцентр» читает состояния: панель (данные HA) или демонстрация. Без Views и Context. */
internal interface EnergyInputs {
    val connected: Boolean
    val synced: Boolean
    fun state(id: String): String?
    fun attributes(id: String): JSONObject?
    /** Значение осталось от прошлой сессии и текущим снимком HA не подтверждено. */
    fun stale(id: String): Boolean
    /**
     * Когда HA в последний раз обновил значение (last_updated), мс по часам планшета; null — метки нет. Новый снимок
     * с прежней меткой её не меняет: возраст — физический, а не «когда пришло на планшет».
     */
    fun updatedAt(id: String): Long? = null
    /** Источник даёт метки времени HA: только тогда проверяется свежесть (демонстрация и расчёты без меток — нет). */
    val timed: Boolean get() = false
    /** Часы планшета, мс UTC. */
    fun now(): Long = System.currentTimeMillis()

    companion object {
        fun from(session: HaSession, devices: DashboardDeviceState) = object : EnergyInputs {
            override val connected get() = session.connected
            override val synced get() = session.synced
            override fun state(id: String) = devices.singleStates[id]
            override fun attributes(id: String) = devices.entityAttributes[id]
            override fun stale(id: String) = id in devices.staleEntities
            override fun updatedAt(id: String) = devices.entityTimes[id]?.updated?.plus(devices.clock.offsetMs)
            override val timed get() = true
        }

        fun from(model: MainUiState) = object : EnergyInputs {
            override val connected get() = model.haSession.connected
            override val synced get() = model.haSession.synced
            override fun state(id: String) = model.singleStates[id]
            override fun attributes(id: String) = model.entityAttributes[id]
            override fun stale(id: String) = id in model.staleEntities
            override fun updatedAt(id: String) = model.entityTimes[id]?.updated?.plus(model.haClockOffsetMs)
            override val timed get() = true
        }
    }
}

/** Насколько можно верить показанию. Подтверждённый ноль — [VALID]; неизвестное нулём не становится. */
internal enum class EnergyQuality(val title: String) {
    VALID("в порядке"), ESTIMATED("расчёт"), MANUAL("вручную"), PARTIAL("частично"), STALE("устарело"),
    UNAVAILABLE("недоступно"), INVALID("неверное значение"), UNCONFIGURED("не настроено"),
    /**
     * Значение есть, но его свежесть не подтверждена: дольше допустимого не обновлялось и нет heartbeat. Показывается
     * серым с возрастом; потоки, история, обучение, прогноз, оповещения и команды его не используют (EC-AUD-001).
     */
    UNCONFIRMED("не подтверждено")
}

/** Одно показание роли в единицах панели (Вт, В, А, Гц, кВт·ч, %, °C; для датчиков «да/нет» — 1 или 0). */
internal data class EnergyMeasure(
    val value: Double? = null,
    val text: String? = null,
    val quality: EnergyQuality = EnergyQuality.UNCONFIGURED,
    val reason: String = "",
    val entityId: String = "",
    /** 0 — основной источник, больше — резервный; −1 — не из источника (расчёт, вручную, нет). */
    val source: Int = -1,
    /** Основной и резервный источники исправны, но показывают разное. */
    val conflict: Boolean = false,
    /** Возраст подтверждения свежести, мс (метка устройства, heartbeat или last_updated HA); null — неизвестен. */
    val ageMs: Long? = null
) {
    /** Значение можно показывать как текущее (неподтверждённое — серым и с возрастом). */
    val shown get() = quality == EnergyQuality.VALID || quality == EnergyQuality.ESTIMATED || quality == EnergyQuality.PARTIAL ||
        quality == EnergyQuality.MANUAL || quality == EnergyQuality.UNCONFIRMED
    /** Текущее измеренное или рассчитанное число; устаревшее, ручное и неверное — null. */
    val number: Double? get() = value.takeIf { quality == EnergyQuality.VALID || quality == EnergyQuality.ESTIMATED || quality == EnergyQuality.PARTIAL }
    /** Число из живого источника HA: только ему верят потоки, оповещения и автоматика. */
    val live: Double? get() = value.takeIf { quality == EnergyQuality.VALID }
    val backup get() = source > 0
    val configured get() = quality != EnergyQuality.UNCONFIGURED

    companion object {
        val NONE = EnergyMeasure()
        fun calc(value: Double?, partial: Boolean = false, reason: String = "") =
            if (value == null || !value.isFinite()) EnergyMeasure(quality = EnergyQuality.UNAVAILABLE, reason = reason)
            else EnergyMeasure(value, quality = if (partial) EnergyQuality.PARTIAL else EnergyQuality.ESTIMATED, reason = reason)
    }
}

/** Память выбора источников одной энергосистемы: какой источник роли сейчас работает и когда основной снова стал исправен. */
internal class EnergySourceMemory {
    private val active = HashMap<String, Int>()
    private val primaryOkSince = HashMap<String, Long>()

    fun activeOf(role: String) = active[role] ?: 0

    /** Источник для роли: первый исправный; с резервного на основной — после [recoverMs] исправной работы основного. */
    fun choose(role: String, firstValid: Int, primaryValid: Boolean, backupStillValid: Boolean, now: Long, recoverMs: Long): Int {
        val current = active[role] ?: 0
        if (firstValid < 0) { primaryOkSince.remove(role); return -1 }
        if (current > 0 && primaryValid && backupStillValid) {
            val since = primaryOkSince.getOrPut(role) { now }
            if (now - since < recoverMs) return current
        }
        if (!primaryValid) primaryOkSince.remove(role)
        active[role] = firstValid
        if (firstValid == 0) primaryOkSince.remove(role)
        return firstValid
    }

    fun clear() { active.clear(); primaryOkSince.clear() }
    fun restore(other: EnergySourceMemory) { clear(); active.putAll(other.active); primaryOkSince.putAll(other.primaryOkSince) }
}

/** Срез показаний всех ролей на один момент. */
internal class EnergyTelemetry(private val measures: Map<String, EnergyMeasure>, val connected: Boolean, val synced: Boolean) {
    fun of(role: String): EnergyMeasure = measures[role] ?: EnergyMeasure.NONE
    val all: Map<String, EnergyMeasure> get() = measures

    companion object {
        /** Допуск «чуть меньше нуля» у солнца и дома — шум датчика, а не ошибка. */
        const val NEGATIVE_TOLERANCE_W = 50.0
        private val ON = setOf("on", "true", "yes", "1", "home", "open", "connected", "online", "да", "вкл", "есть", "above_horizon")
        internal val OFF = setOf("off", "false", "no", "0", "not_home", "closed", "disconnected", "offline", "нет", "выкл", "below_horizon")

        fun read(config: EnergyConfig, inputs: EnergyInputs, memory: EnergySourceMemory, now: Long): EnergyTelemetry {
            val recoverMs = config.grid.primaryRecoverSec * 1_000L
            val result = LinkedHashMap<String, EnergyMeasure>()
            config.catalog().forEach { def -> result[def.id] = role(def, config.role(def.id), inputs, memory, now, recoverMs, config.ratedPowerW) }
            return EnergyTelemetry(result, inputs.connected, inputs.synced)
        }

        fun role(def: EnergyRoles.Def, role: EnergyConfig.Role, inputs: EnergyInputs, memory: EnergySourceMemory, now: Long,
                 recoverMs: Long, ratedW: Double = 0.0): EnergyMeasure {
            val sources = role.sources.filter { it.entityId.isNotBlank() }
            if (sources.isEmpty()) {
                return if (role.manual != null && def.manual) EnergyMeasure(role.manual, quality = EnergyQuality.MANUAL, reason = "введено вручную")
                else EnergyMeasure.NONE
            }
            // Один и тот же физический датчик дважды — не резерв: второй раз он ничего не подтверждает (EC-AUD-020).
            val seen = HashSet<String>()
            val read = sources.mapIndexed { index, source ->
                val key = source.entityId.trim() + "#" + source.attribute
                if (!seen.add(key)) EnergyMeasure(quality = EnergyQuality.INVALID, reason = "резерв повторяет другой источник", entityId = source.entityId.trim(), source = index)
                else checked(def, source(def.kind, source, inputs), ratedW).let { fresh(def, role.fresh, source, it, inputs) }.copy(source = index)
            }
            val firstValid = read.indexOfFirst { it.quality == EnergyQuality.VALID }
            val current = memory.activeOf(def.id)
            val chosen = memory.choose(def.id, firstValid, read[0].quality == EnergyQuality.VALID,
                read.getOrNull(current)?.quality == EnergyQuality.VALID, now, recoverMs)
            if (chosen < 0) {
                // Ни один источник не исправен: показываем, что случилось с основным (или последнее известное — серым).
                return read.firstOrNull { it.quality == EnergyQuality.STALE && it.value != null } ?: read[0]
            }
            val picked = read[chosen]
            val other = read.withIndex().firstOrNull { (i, m) -> i != chosen && m.quality == EnergyQuality.VALID }?.value
            val conflict = other?.value != null && picked.value != null && differs(def.kind, picked.value, other.value!!)
            return picked.copy(conflict = conflict, reason = if (chosen > 0) "резервный источник" else picked.reason)
        }

        /**
         * Свежесть исправного показания (EC-AUD-001): метка устройства в атрибуте, heartbeat или last_updated HA — не старше
         * допустимого. Нет подтверждения — [EnergyQuality.UNCONFIRMED] (не поломка: число могло просто не меняться);
         * просроченный heartbeat или метка устройства — [EnergyQuality.STALE]. Без меток времени (демонстрация) — как есть.
         */
        fun fresh(def: EnergyRoles.Def, policy: EnergyConfig.Freshness, source: EnergyConfig.Source, m: EnergyMeasure, inputs: EnergyInputs): EnergyMeasure {
            if (m.quality != EnergyQuality.VALID || !inputs.timed) return m
            val now = inputs.now()
            val id = source.entityId.trim()
            val maxAgeMs = (if (policy.maxAgeSec > 0) policy.maxAgeSec else EnergyRoles.defaultMaxAgeSec(def)) * 1_000L
            val heartbeat = policy.heartbeat.trim()
            val evidence: Long?
            val strong: Boolean
            when {
                policy.attribute.isNotBlank() -> {
                    evidence = HaTime.parseAny(inputs.attributes(id)?.opt(policy.attribute.trim())?.takeIf { it != JSONObject.NULL }?.toString())
                    strong = true
                    if (evidence == null) return m.copy(quality = EnergyQuality.UNCONFIRMED, reason = "нет метки времени устройства")
                }
                heartbeat.isNotEmpty() -> {
                    val state = inputs.state(heartbeat)
                    if (inputs.stale(heartbeat) || state == null || state == "unavailable" || state == "unknown")
                        return m.copy(quality = EnergyQuality.STALE, reason = "heartbeat не отвечает")
                    if (state.lowercase(Locale.ROOT) in OFF) return m.copy(quality = EnergyQuality.STALE, reason = "устройство не на связи")
                    evidence = HaTime.parseAny(state) ?: inputs.updatedAt(heartbeat)
                    strong = true
                }
                else -> { evidence = inputs.updatedAt(id); strong = false }
            }
            if (evidence == null) return if (maxAgeMs > 0) m.copy(quality = EnergyQuality.UNCONFIRMED, reason = "нет метки времени HA") else m
            val age = (now - evidence).coerceAtLeast(0L)
            if (maxAgeMs <= 0 || age <= maxAgeMs) return m.copy(ageMs = age)
            val text = EnergyText.lasting(age)
            return if (strong) m.copy(quality = EnergyQuality.STALE, reason = "нет подтверждения $text", ageMs = age)
                else m.copy(quality = EnergyQuality.UNCONFIRMED, reason = "не обновлялось $text", ageMs = age)
        }

        /**
         * Правдоподобие по роли после приведения единиц (EC-AUD-021): солнце и дом не бывают заметно отрицательными,
         * мощность не больше разумного предела (10 номиналов инвертора, без номинала — 1 МВт), ток — 10 кА.
         */
        fun checked(def: EnergyRoles.Def, m: EnergyMeasure, ratedW: Double): EnergyMeasure {
            val v = m.value ?: return m
            if (m.quality != EnergyQuality.VALID) return m
            fun bad(why: String) = m.copy(value = null, quality = EnergyQuality.INVALID, reason = why)
            return when (def.kind) {
                EnergyRoles.Kind.POWER, EnergyRoles.Kind.APPARENT -> {
                    val limit = if (ratedW > 0) ratedW * 10 else 1_000_000.0
                    val signedNeverNegative = def.node == EnergyRoles.Node.PV || def.id == EnergyRoles.HOUSE_POWER || def.id == EnergyRoles.HOUSE_APPARENT
                    when {
                        abs(v) > limit -> {
                            val actual = EnergyText.value(def.kind, m)
                            val maximum = EnergyText.value(def.kind, m.copy(value = limit))
                            val hint = if (ratedW > 0) " (10 номиналов). Проверьте Вт/кВт" else ""
                            bad("$actual за пределом $maximum$hint")
                        }
                        signedNeverNegative && v < -NEGATIVE_TOLERANCE_W -> bad("отрицательное значение для этой роли: ${EnergyText.power(v, signed = true)}")
                        else -> m
                    }
                }
                EnergyRoles.Kind.CURRENT -> if (abs(v) > 10_000) bad("неправдоподобно: ${EnergyText.number(v, 0)} А") else m
                else -> m
            }
        }

        /** Расхождение двух исправных источников одной величины: больше 15 % и больше порога «шума» единицы. */
        fun differs(kind: EnergyRoles.Kind, a: Double, b: Double): Boolean {
            if (kind == EnergyRoles.Kind.BINARY) return a != b
            val floor = when (kind) {
                EnergyRoles.Kind.POWER, EnergyRoles.Kind.APPARENT -> 100.0
                EnergyRoles.Kind.VOLTAGE -> 5.0
                EnergyRoles.Kind.CURRENT -> 2.0
                EnergyRoles.Kind.FREQUENCY -> 0.5
                EnergyRoles.Kind.PERCENT -> 5.0
                EnergyRoles.Kind.TEMPERATURE -> 5.0
                else -> return false
            }
            val diff = abs(a - b)
            return diff > floor && diff > 0.15 * max(abs(a), abs(b))
        }

        fun source(kind: EnergyRoles.Kind, source: EnergyConfig.Source, inputs: EnergyInputs): EnergyMeasure {
            val id = source.entityId.trim()
            val attributes = inputs.attributes(id)
            val raw: String? = if (source.attribute.isBlank()) inputs.state(id)
                else attributes?.opt(source.attribute)?.takeIf { it != JSONObject.NULL }?.toString()
            val unit = source.unit.ifBlank { if (source.attribute.isBlank()) attributes?.optString("unit_of_measurement").orEmpty() else "" }
            if (!inputs.connected || !inputs.synced || inputs.stale(id)) {
                // Последнее известное значение — серым и с пометкой; для потоков и управления оно не годится.
                val last = raw?.let { parse(kind, it, unit, source.invert) }?.takeIf { it.quality == EnergyQuality.VALID }
                val why = if (!inputs.connected) "нет связи с Home Assistant" else if (!inputs.synced) "синхронизация" else "не подтверждено после переподключения"
                return EnergyMeasure(last?.value, last?.text, EnergyQuality.STALE, why, id)
            }
            if (raw == null) return EnergyMeasure(quality = EnergyQuality.UNAVAILABLE, reason = "нет такой сущности", entityId = id)
            val state = inputs.state(id)
            if (state == "unavailable" || state == "unknown" || raw.isBlank() || raw == "unavailable" || raw == "unknown") {
                return EnergyMeasure(quality = EnergyQuality.UNAVAILABLE, reason = if (state == "unavailable") "датчик недоступен" else "значение неизвестно", entityId = id)
            }
            return parse(kind, raw, unit, source.invert).copy(entityId = id)
        }

        /** Разбор и приведение к единицам панели. Неверная единица — не число: «ВА» не подставляется вместо «Вт». */
        fun parse(kind: EnergyRoles.Kind, raw: String, unit: String, invert: Boolean): EnergyMeasure {
            fun invalid(why: String) = EnergyMeasure(quality = EnergyQuality.INVALID, reason = why)
            val text = raw.trim()
            if (kind == EnergyRoles.Kind.TEXT) return EnergyMeasure(text = text, quality = EnergyQuality.VALID)
            if (kind == EnergyRoles.Kind.BINARY) {
                val word = text.lowercase(Locale.ROOT)
                val on = when {
                    word in ON -> true
                    word in OFF -> false
                    else -> word.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }?.let { it != 0.0 } ?: return invalid("ожидалось «вкл/выкл», получено «$text»")
                }
                return EnergyMeasure(if (on != invert) 1.0 else 0.0, quality = EnergyQuality.VALID)
            }
            val number = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: return invalid("не число: «${text.take(24)}»")
            val u = unit.trim().lowercase(Locale.ROOT).replace(" ", "")
            val factor: Double? = EnergyUnits.factor(kind, unit)
            factor ?: return invalid("единица «$unit» не подходит (нужно ${kind.unit})")
            var value = number * factor
            if (kind == EnergyRoles.Kind.TEMPERATURE) value = when (u) { "°f", "f" -> (number - 32) * 5 / 9; "k" -> number - 273.15; else -> number }
            if (invert) value = -value
            if (!value.isFinite()) return invalid("слишком большое число")
            val bad = when (kind) {
                EnergyRoles.Kind.PERCENT -> value < 0 || value > 100
                EnergyRoles.Kind.VOLTAGE -> value < 0 || value > 1_000_000
                EnergyRoles.Kind.FREQUENCY -> value < 0 || value > 1_000
                EnergyRoles.Kind.TEMPERATURE -> value < -100 || value > 300
                EnergyRoles.Kind.ENERGY -> value < 0
                else -> false
            }
            if (bad) return invalid("вне допустимых пределов: ${EnergyText.number(value, 1)} ${kind.unit}")
            return EnergyMeasure(if (value == 0.0) 0.0 else value, quality = EnergyQuality.VALID)
        }
    }
}

/**
 * Множитель единицы к единице панели (EC-AUD-021). Приставки СИ различаются регистром: «mW» — милливатт, «MW» — мегаватт;
 * написанное одним регистром «mw» неоднозначно и не принимается. Основа единицы регистр не различает («kw», «KW» — киловатт).
 */
internal object EnergyUnits {
    private val BASE = mapOf(
        EnergyRoles.Kind.POWER to listOf("w", "вт"), EnergyRoles.Kind.APPARENT to listOf("va", "ва"),
        EnergyRoles.Kind.VOLTAGE to listOf("v", "в"), EnergyRoles.Kind.CURRENT to listOf("a", "а"),
        EnergyRoles.Kind.FREQUENCY to listOf("hz", "гц"), EnergyRoles.Kind.ENERGY to listOf("wh", "вт·ч", "втч", "вт*ч"))

    fun factor(kind: EnergyRoles.Kind, unit: String): Double? {
        val raw = unit.trim().replace(" ", "")
        if (raw.isEmpty()) return 1.0
        val lower = raw.lowercase(Locale.ROOT)
        when (kind) {
            EnergyRoles.Kind.PERCENT -> return if (lower == "%") 1.0 else null
            EnergyRoles.Kind.TEMPERATURE -> return if (lower in setOf("°c", "c", "°с", "с", "c°", "с°", "℃", "°f", "f", "k")) 1.0 else null
            EnergyRoles.Kind.BINARY, EnergyRoles.Kind.TEXT, EnergyRoles.Kind.NUMBER -> return 1.0
            else -> {}
        }
        val bases = BASE[kind] ?: return null
        val base = bases.firstOrNull { lower.endsWith(it) } ?: return null
        val prefix = raw.substring(0, raw.length - base.length)
        // «mw», «мвт» одним регистром: милли или мега — не понять; лучше «неверная единица», чем ошибка в миллиард раз.
        if ((prefix == "m" || prefix == "м") && raw == lower) return null
        val scale = when (prefix) {
            "" -> 1.0
            "k", "K", "к", "К" -> 1e3
            "M", "М" -> 1e6
            "G", "Г" -> 1e9
            "m", "м" -> 1e-3
            else -> return null
        }
        // Энергия — в кВт·ч: «Wh» → 0,001.
        return if (kind == EnergyRoles.Kind.ENERGY) scale / 1e3 else scale
    }
}

/** Числа и подписи «Энергоцентра» по-русски: десятичная запятая, «−» у разряда, без «−0». */
internal object EnergyText {
    val RU: Locale = Locale("ru")

    fun number(value: Double, decimals: Int) = BatteryFormat.decimal(value, decimals, RU)

    /** «2,84 кВт» / «640 Вт» / «—». Число не обрезается сверху: 12 кВт — это 12,0 кВт. */
    fun power(watts: Double?, signed: Boolean = false, idleW: Double = 0.0): String {
        if (watts == null || !watts.isFinite()) return "—"
        val magnitude = abs(watts)
        val sign = if (!signed || magnitude <= idleW || magnitude < 0.5) "" else if (watts > 0) "+" else "−"
        return sign + if (magnitude >= 999.5) number(magnitude / 1_000, if (magnitude >= 99_950) 0 else if (magnitude >= 9_995) 1 else 2) + " кВт"
            else number(magnitude, 0) + " Вт"
    }

    fun volts(value: Double?, decimals: Int? = null): String =
        if (value == null) "—" else number(value, decimals ?: if (value < 100) 1 else 0) + " В"

    fun hertz(value: Double?) = if (value == null) "—" else number(value, 1) + " Гц"
    fun percent(value: Double?) = if (value == null) "—" else number(value, 0) + "%"
    fun kwh(value: Double?) = if (value == null) "—" else number(value, if (value >= 100) 0 else 1) + " кВт·ч"
    fun amps(value: Double?) = if (value == null) "—" else number(value, 1) + " А"
    fun celsius(value: Double?) = if (value == null) "—" else number(value, 0) + " °C"

    /** «≈ 45 мин», «≈ 3 ч», «≈ 4 ч 30 мин», «≈ 2 д»: оценка, а не обещание. */
    fun about(seconds: Double?): String {
        if (seconds == null || !seconds.isFinite() || seconds < 0) return "—"
        val minutes = seconds / 60.0
        return when {
            minutes < 1 -> "меньше минуты"
            minutes < 55 -> "≈ ${(Math.round(minutes / 5.0) * 5).coerceAtLeast(1)} мин"
            minutes < 6 * 60 -> {
                val rounded = Math.round(minutes / 10.0) * 10
                val h = rounded / 60
                val m = rounded % 60
                if (m == 0L) "≈ $h ч" else "≈ $h ч $m мин"
            }
            minutes < 48 * 60 -> "≈ ${Math.round(minutes / 60.0)} ч"
            else -> "≈ ${Math.round(minutes / 1440.0)} д"
        }
    }

    /** Длительность, которая уже идёт: «12 мин», «2 ч 05 мин», «1 д 3 ч». */
    fun lasting(ms: Long): String {
        val minutes = (ms / 60_000L).coerceAtLeast(0)
        return when {
            minutes < 1 -> "меньше минуты"
            minutes < 60 -> "$minutes мин"
            minutes < 1_440 -> "${minutes / 60} ч ${String.format(Locale.ROOT, "%02d", minutes % 60)} мин"
            else -> "${minutes / 1_440} д ${(minutes % 1_440) / 60} ч"
        }
    }

    fun value(kind: EnergyRoles.Kind, m: EnergyMeasure, decimals: Int? = null): String {
        if (m.text != null && m.value == null) return m.text
        val v = m.value ?: return when (m.quality) {
            EnergyQuality.UNCONFIGURED -> "—"
            EnergyQuality.UNAVAILABLE -> "Недоступно"
            EnergyQuality.INVALID -> "Ошибка"
            else -> "—"
        }
        return when (kind) {
            EnergyRoles.Kind.POWER -> if (decimals != null) number(v, decimals) + " Вт" else power(v, signed = v < 0)
            EnergyRoles.Kind.VOLTAGE -> volts(v, decimals)
            EnergyRoles.Kind.CURRENT -> number(v, decimals ?: 1) + " А"
            EnergyRoles.Kind.FREQUENCY -> number(v, decimals ?: 1) + " Гц"
            EnergyRoles.Kind.ENERGY -> number(v, decimals ?: 1) + " кВт·ч"
            EnergyRoles.Kind.PERCENT -> number(v, decimals ?: 0) + "%"
            EnergyRoles.Kind.TEMPERATURE -> number(v, decimals ?: 0) + " °C"
            EnergyRoles.Kind.APPARENT -> number(v, decimals ?: 0) + " ВА"
            EnergyRoles.Kind.BINARY -> if (v != 0.0) "Да" else "Нет"
            EnergyRoles.Kind.NUMBER -> number(v, decimals ?: 0)
            EnergyRoles.Kind.TEXT -> m.text ?: "—"
        }
    }
}
