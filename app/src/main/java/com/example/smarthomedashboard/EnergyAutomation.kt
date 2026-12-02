package com.example.smarthomedashboard

import java.util.Calendar

/**
 * Локальные правила «Энергоцентра» (docs/energy-center.md, «Автоматика»). Чистая логика: решает, какое правило пора
 * выполнить; саму команду отдаёт [EnergyCommands] — с теми же проверками, что и ручная.
 *
 * Правило срабатывает только когда всё сразу: режим «Автоматически», этот планшет назначен исполнителем, правило
 * разрешено владельцем под PIN, сервер HA тот же, на котором разрешали, сейчас его время и день, все условия выполнены
 * по живым данным (не устаревшим и не расходящимся), прошла пауза после прошлого срабатывания. Пропущенное время не
 * «догоняется»: после простоя панель смотрит только на то, что есть сейчас. В демонстрации правила не работают.
 */
internal class EnergyAutomation {
    class Due(val rule: EnergyRuleConfig, val control: EnergyControlConfig, val occurrence: String, val windowEndWall: Long)

    /**
     * Что правило уже сделало в своём случае окна (EC-AUD-012): переживает перезапуск ([save]/[load]) — после рестарта в
     * активном окне и в повторный час перевода часов действие не дублируется. [done] снимается, когда условия правила
     * увидены невыполненными: новый эпизод в том же окне — новое действие (с паузой).
     */
    private data class Memo(val occurrence: String, val firedWall: Long, val done: Boolean)

    private val memos = HashMap<String, Memo>()
    private val firedAt = HashMap<String, Long>()
    private val retryAfter = HashMap<String, Long>()
    /** Группа функций (режим, заряд…) занята правилом до конца его окна и не меньше [DWELL_MS]: второе правило не спорит. */
    private val leases = HashMap<String, Pair<String, Long>>()
    /** Ручная команда этой группы важнее правил до этого времени (часы). */
    private val manualHold = HashMap<String, Long>()
    /** Сохранённое состояние прочитано: до этого правила молчат — иначе после перезапуска возможен повтор. */
    var loaded = false
        private set
    private var firstSeen: Long? = null
    /** Отсрочка после запуска (в тестах расписания — 0). */
    internal var startupGraceMs = STARTUP_GRACE_MS
    var dirty = false
        private set

    /** Почему автоматика сейчас не действует; null — действует. */
    fun idleReason(config: EnergyConfig, state: EnergyState, instance: String?, device: String? = null): String? = when {
        config.demo.enabled || state.demo -> "демонстрация"
        config.readOnly -> "плитка настроена более новой версией приложения"
        config.smart.mode != EnergyConfig.SmartMode.AUTO -> "режим «${config.smart.mode.title}»"
        !config.smart.localExecutor -> "этот планшет не назначен исполнителем"
        instance == null -> "сервер Home Assistant ещё не определён"
        config.smart.armedInstance != instance -> "автоматика разрешалась для другого сервера Home Assistant"
        // Серверного арбитра между планшетами нет: правила исполняет только тот планшет, на котором их разрешили (EC-AUD-012).
        device != null && config.smart.armedDevice != device -> "автоматика разрешалась на другом планшете"
        state.link != EnergyState.Link.OK -> "нет связи с Home Assistant"
        !loaded -> "состояние правил ещё не прочитано из базы"
        state.conflicts.isNotEmpty() -> "датчики расходятся: ${state.conflicts.first()}"
        state.inverter.fault != null -> "авария"
        state.inverter.faultUnknown -> "состояние аварии неизвестно"
        else -> null
    }

    /**
     * Правила, которые пора выполнить сейчас. [wallNow] — часы (мс), [now] — монотонные мс, [zone] — пояс HA.
     * [entityState] — состояние сущности HA (серверное правило ещё включено — локальное ждёт).
     */
    fun due(config: EnergyConfig, state: EnergyState, instance: String?, now: Long, wallNow: Long,
            zone: java.util.TimeZone = java.util.TimeZone.getDefault(), device: String? = null,
            entityState: (String) -> String? = { null }): List<Due> {
        if (idleReason(config, state, instance, device) != null) return emptyList()
        if (!loaded) return emptyList()
        // Отсрочка после запуска: сначала свежие данные, потом решения (опасного «догона» нет).
        val since = firstSeen ?: now.also { firstSeen = it }
        if (now - since < startupGraceMs) return emptyList()
        val calendar = Calendar.getInstance(zone).apply { timeInMillis = wallNow }
        val minute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val weekday = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7   // 0 — понедельник
        val groups = HashSet<String>()
        val out = ArrayList<Due>()
        config.rules.filter { it.effectiveArmed && it.executor == EnergyRuleConfig.Executor.LOCAL }.forEach { rule ->
            if (rule.problem(config) != null) return@forEach
            val control = config.controls.firstOrNull { it.id == rule.controlId } ?: return@forEach
            if (!inWindow(rule, minute, weekday)) return@forEach
            val occurrence = occurrence(rule, calendar, minute)
            val memo = memos[rule.id]?.takeIf { it.occurrence == occurrence }
            if (rule.conditions.any { !holds(it, state) }) {
                // Условия перестали выполняться — следующий эпизод того же окна может снова действовать.
                if (memo?.done == true) { memos[rule.id] = memo.copy(done = false); dirty = true }
                return@forEach
            }
            if (memo?.done == true) return@forEach
            val last = memos[rule.id]?.firedWall
            if (last != null && wallNow - last in 0 until rule.cooldownMin * 60_000L) return@forEach
            firedAt[rule.id]?.let { if (now - it < rule.cooldownMin * 60_000L) return@forEach }
            retryAfter[rule.id]?.let { if (now < it) return@forEach }
            // Перенос «сервер → планшет»: пока серверная автоматизация правила включена, планшет её не дублирует.
            if (rule.haAutomation.isNotBlank() && entityState(rule.haAutomation) != "off") return@forEach
            val group = control.kind.group
            manualHold[group]?.let { if (wallNow < it) return@forEach }
            leases[group]?.let { (owner, until) -> if (owner != rule.id && wallNow < until) return@forEach }
            if (!groups.add(group)) return@forEach
            out += Due(rule, control, occurrence, windowEnd(rule, calendar, minute))
        }
        return out
    }

    /**
     * Итог попытки: отправлено или «уже установлено» — случай окна занят, группа удержана; отказ — повтор не раньше
     * [RETRY_MS] и пауза правила не тратится (EC-AUD-012).
     */
    fun outcome(due: Due, refused: String?, now: Long, wallNow: Long) {
        if (refused == null || refused == ALREADY) {
            memos[due.rule.id] = Memo(due.occurrence, wallNow, done = true)
            firedAt[due.rule.id] = now
            retryAfter.remove(due.rule.id)
            leases[due.control.kind.group] = due.rule.id to maxOf(due.windowEndWall, wallNow + DWELL_MS)
            dirty = true
        } else retryAfter[due.rule.id] = now + RETRY_MS
    }

    /** Ручная команда группы: правила этой группы ждут [MANUAL_HOLD_MS] (ручное важнее автоматического). */
    fun manual(group: String, wallNow: Long) { manualHold[group] = wallNow + MANUAL_HOLD_MS; leases.remove(group); dirty = true }

    fun forget(ruleIds: Set<String>) {
        firedAt.keys.retainAll(ruleIds); retryAfter.keys.retainAll(ruleIds)
        if (memos.keys.retainAll(ruleIds)) dirty = true
        leases.values.removeAll { it.first !in ruleIds }
    }

    /** Сохранённое состояние правил (JSON); null — нечего сохранять. */
    fun save(): String {
        dirty = false
        val json = org.json.JSONObject()
        memos.forEach { (id, m) -> json.put(id, org.json.JSONObject().put("occ", m.occurrence).put("at", m.firedWall).put("done", m.done)) }
        // Ручная команда и удержание группы переживают перезапуск: иначе правило в том же окне перебило бы выбор владельца.
        if (manualHold.isNotEmpty()) json.put(KEY_MANUAL, org.json.JSONObject(manualHold.mapValues { it.value }))
        if (leases.isNotEmpty()) json.put(KEY_LEASES, org.json.JSONObject().apply { leases.forEach { (g, l) -> put(g, org.json.JSONArray().put(l.first).put(l.second)) } })
        return json.toString()
    }

    fun load(saved: String?) {
        memos.clear()
        saved?.let { text ->
            runCatching { org.json.JSONObject(text) }.getOrNull()?.let { json ->
                json.keys().forEach { id ->
                    when (id) {
                        KEY_MANUAL -> json.optJSONObject(id)?.let { m -> m.keys().forEach { g -> m.optLong(g).takeIf { it > 0 }?.let { manualHold[g] = it } } }
                        KEY_LEASES -> json.optJSONObject(id)?.let { m -> m.keys().forEach { g ->
                            m.optJSONArray(g)?.takeIf { it.length() == 2 }?.let { a -> leases[g] = a.optString(0) to a.optLong(1) } } }
                        else -> json.optJSONObject(id)?.let { m -> memos[id] = Memo(m.optString("occ"), m.optLong("at"), m.optBoolean("done")) }
                    }
                }
            }
        }
        loaded = true
        dirty = false
    }

    /** Другой сервер или очистка истории: состояние правил прежнего пространства имён к новому не относится. */
    fun reset() { memos.clear(); firedAt.clear(); retryAfter.clear(); leases.clear(); manualHold.clear(); loaded = false; firstSeen = null; dirty = false }

    companion object {
        const val ALREADY = "Уже установлено"
        private const val KEY_MANUAL = "~manual"
        private const val KEY_LEASES = "~leases"
        const val STARTUP_GRACE_MS = 60_000L
        const val RETRY_MS = 5 * 60_000L
        const val DWELL_MS = 10 * 60_000L
        const val MANUAL_HOLD_MS = 2 * 3_600_000L

        /**
         * Случай окна: дата начала окна в поясе HA (для окна через полночь после полуночи — вчерашняя). Повторный час при
         * переводе часов назад — тот же случай.
         */
        fun occurrence(rule: EnergyRuleConfig, now: Calendar, minute: Int): String {
            val start = now.clone() as Calendar
            if (rule.fromMinute > rule.toMinute && minute < rule.toMinute) start.add(Calendar.DAY_OF_MONTH, -1)
            return "%04d-%02d-%02d@%d".format(start.get(Calendar.YEAR), start.get(Calendar.MONTH) + 1, start.get(Calendar.DAY_OF_MONTH), rule.fromMinute)
        }

        /** Конец текущего окна (часы, мс). Весь день — до полуночи. */
        fun windowEnd(rule: EnergyRuleConfig, now: Calendar, minute: Int): Long {
            val end = now.clone() as Calendar
            end.set(Calendar.SECOND, 0); end.set(Calendar.MILLISECOND, 0)
            when {
                rule.fromMinute == rule.toMinute -> { end.add(Calendar.DAY_OF_MONTH, 1); end.set(Calendar.HOUR_OF_DAY, 0); end.set(Calendar.MINUTE, 0) }
                rule.fromMinute < rule.toMinute || minute < rule.toMinute -> { end.set(Calendar.HOUR_OF_DAY, rule.toMinute / 60); end.set(Calendar.MINUTE, rule.toMinute % 60) }
                else -> { end.add(Calendar.DAY_OF_MONTH, 1); end.set(Calendar.HOUR_OF_DAY, rule.toMinute / 60); end.set(Calendar.MINUTE, rule.toMinute % 60) }
            }
            return end.timeInMillis
        }

        /** Окно времени правила; через полночь — допустимо; день недели — по началу окна. */
        fun inWindow(rule: EnergyRuleConfig, minute: Int, weekday: Int): Boolean {
            fun dayOk(day: Int) = rule.days == 0 || rule.days and (1 shl day) != 0
            return when {
                rule.fromMinute == rule.toMinute -> dayOk(weekday)
                rule.fromMinute < rule.toMinute -> minute in rule.fromMinute until rule.toMinute && dayOk(weekday)
                minute >= rule.fromMinute -> dayOk(weekday)
                minute < rule.toMinute -> dayOk((weekday + 6) % 7)
                else -> false
            }
        }

        /** Условие по живому показанию; неизвестное значение условие не выполняет. Сеть «есть» — только в норме. */
        fun holds(condition: EnergyRuleConfig.Condition, state: EnergyState): Boolean {
            val value: Double = when (condition.what) {
                EnergyRuleConfig.SOC -> state.battery.soc.live
                EnergyRuleConfig.PV -> state.pv.power.live
                EnergyRuleConfig.HOUSE -> state.house.power.live
                // «Сеть неисправна» — ни «есть», ни «нет»: условие не выполняется (EC-AUD-002).
                EnergyRuleConfig.GRID -> when (state.grid.status) {
                    EnergyState.GridStatus.PRESENT -> 1.0
                    EnergyState.GridStatus.ABSENT -> 0.0
                    EnergyState.GridStatus.FAULTY, EnergyState.GridStatus.UNKNOWN -> null
                }
                else -> null
            } ?: return false
            return if (condition.below) value < condition.value else value > condition.value
        }

        fun describe(rule: EnergyRuleConfig, control: EnergyControlConfig?): String = buildString {
            append(if (rule.fromMinute == rule.toMinute) "В любое время" else "С ${clock(rule.fromMinute)} до ${clock(rule.toMinute)}")
            if (rule.days != 0) append(", ").append(DAYS.filterIndexed { i, _ -> rule.days and (1 shl i) != 0 }.joinToString(" "))
            rule.conditions.forEach { c -> append(", если ").append(EnergyRuleConfig.SUBJECTS[c.what] ?: c.what).append(if (c.below) " меньше " else " больше ").append(EnergyText.number(c.value, 0)) }
            if (rule.executor == EnergyRuleConfig.Executor.HA) append(" — выполняет Home Assistant: ").append(rule.haAutomation.ifBlank { "автоматизация не выбрана" })
            else append(" → ").append(control?.label ?: "функция не выбрана").append(": ").append(rule.value.ifBlank { "значение не задано" })
            if (rule.damaged.isNotEmpty()) append(" · повреждено: ").append(rule.damaged)
        }

        fun clock(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)
        val DAYS = listOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")

    }
}

/**
 * Прогноз «Энергоцентра» без облака (docs/energy-center-audit-fixes.md, «Этап F»): типичный профиль потребления и
 * выработки по часам суток (пояс HA, будни и выходные отдельно, если наблюдений хватает) из собственной истории, затем
 * расчёт энергии АКБ по шагам настоящего времени: первый шаг — остаток текущего часа, последний — до самого конца
 * горизонта (06:50 → 07:00 — это 10 минут, а не час). Это оценка, а не защита оборудования.
 *
 * Каждый шаг знает, был ли расход дома за этот час в профиле. Нет — шаг считается дважды: типично (медиана известных
 * часов) и осторожно (наибольший известный расход); прогноз неполный и «хватит» не говорит (EC-AUD-014). Энергия выше
 * цели не обрезается — ограничивается только прирост (EC-AUD-015). Заряд и разряд ограничены мощностью, расход дома (AC)
 * пересчитывается в энергию АКБ через КПД инвертора и АКБ (EC-AUD-024, 026).
 */
internal object EnergyForecast {
    class Result(
        /** Заряд по шагам, %: первый — сейчас; типичный и осторожный вариант. */
        val soc: List<Double>,
        val cautiousSoc: List<Double>,
        val minSoc: Double,
        val cautiousMinSoc: Double,
        /** Через сколько часов (с дробью) заряд дойдёт до резерва в типичном варианте; null — не дойдёт за горизонт. */
        val hoursToReserve: Double?,
        val cautiousHoursToReserve: Double?,
        /** Сколько энергии не хватит до резерва за горизонт, кВт·ч (типично / осторожно). */
        val deficitKwh: Double,
        val cautiousDeficitKwh: Double,
        val horizonHours: Double,
        /** Дней истории в профиле. */
        val days: Int,
        val computedAt: Long,
        val gridAvailable: Boolean,
        /** Шагов без расхода дома в профиле: такие считаются осторожно. */
        val missingSteps: Int,
        /** Выработка завтра подогнана под внешний прогноз HA. */
        val pvScaled: Boolean = false,
        /**
         * Сколько расхода дома АКБ не выдаст из-за предела мощности разряда, кВт·ч (типичный вариант): заряд при этом
         * может и не дойти до резерва, но дом нужной мощности не получит (EC-REV-009). Входит и в [deficitKwh].
         */
        val unservedKwh: Double = 0.0
    ) {
        val complete get() = missingSteps == 0
        /**
         * true — до резерва не хватит (по полной траектории или даже осторожно); false — хватит, и это видно по полной
         * траектории; null — данных мало: обещать нельзя.
         */
        val reserveShort: Boolean? get() = when {
            hoursToReserve != null -> true
            complete -> false
            cautiousHoursToReserve != null -> true
            else -> null
        }
        /** Через сколько часов резерв — по тому варианту, который его показал. */
        val reserveInHours: Double? get() = hoursToReserve ?: cautiousHoursToReserve
    }

    /** Почасовой профиль: средняя мощность, Вт, и число наблюдений по часу суток 0–23. */
    class Profile(val hourly: Map<Int, Pair<Double, Int>>) {
        val days get() = hourly.values.minOfOrNull { it.second } ?: 0
        val typicalW: Double? get() = hourly.values.map { it.first }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
        val maxW: Double? get() = hourly.values.maxOfOrNull { it.first }
    }

    const val MIN_DAYS = 3
    const val MIN_HOURS = 12

    /**
     * [now] и [end] — часы (мс UTC), [zone] — пояс HA. [maxChargeW]/[maxDischargeW] 0 — без ограничения. [pvTomorrowKwh] —
     * внешний прогноз выработки на завтра (HA), null — нет.
     */
    fun simulate(socPct: Double, capacityKwh: Double, rules: EnergyConfig.BatteryRules, house: Profile, pv: Profile,
                 now: Long, end: Long, zone: java.util.TimeZone, gridAvailable: Boolean, pvTomorrowKwh: Double? = null): Result? {
        if (capacityKwh <= 0 || socPct !in 0.0..100.0 || end <= now) return null
        if (house.hourly.size < MIN_HOURS || house.days < MIN_DAYS) return null
        val typicalHouse = house.typicalW ?: return null
        val cautiousHouse = house.maxW ?: return null
        val reserve = capacityKwh * rules.reservePct / 100.0
        val targetCap = capacityKwh * rules.targetPct / 100.0
        val calendar = java.util.Calendar.getInstance(zone)
        val today = calendar.apply { timeInMillis = now }.get(java.util.Calendar.DAY_OF_YEAR)
        val pvDay = pv.hourly.values.sumOf { it.first } / 1_000.0
        val pvScale = if (pvTomorrowKwh != null && pvDay > 0.1) (pvTomorrowKwh / pvDay).coerceIn(0.0, 3.0) else null
        class Track(var energy: Double, var deficit: Double = 0.0, var toReserve: Double? = null, var unserved: Double = 0.0) { val soc = arrayListOf(socPct) }
        val typical = Track(capacityKwh * socPct / 100.0)
        val cautious = Track(capacityKwh * socPct / 100.0)
        var t = now
        var elapsed = 0.0
        var missing = 0
        fun step(track: Track, houseW: Double, pvW: Double, hours: Double) {
            // Расход дома — переменный ток за инвертором; солнце и АКБ — постоянный ток до него.
            val netKw = pvW / 1_000.0 - houseW / 1_000.0 / rules.etaInverter
            if (netKw >= 0) {
                val chargeKw = if (rules.maxChargeW > 0) minOf(netKw, rules.maxChargeW / 1_000.0) else netKw
                // Растёт не выше цели; энергия, уже бывшая выше цели, не обрезается.
                track.energy = minOf(track.energy + chargeKw * hours * rules.etaCharge, maxOf(track.energy, targetCap))
            } else if (!gridAvailable) {
                val dischargeKw = if (rules.maxDischargeW > 0) minOf(-netKw, rules.maxDischargeW / 1_000.0) else -netKw
                // Что выше предела мощности разряда, АКБ не выдаст, сколько бы энергии в ней ни было.
                val overLimit = (-netKw - dischargeKw) * hours
                track.unserved += overLimit
                track.deficit += overLimit
                val need = dischargeKw * hours / rules.etaDischarge
                val available = (track.energy - reserve).coerceAtLeast(0.0)
                if (need > available) {
                    track.deficit += (need - available) * rules.etaDischarge
                    if (track.toReserve == null) track.toReserve = elapsed + if (need > 0) hours * available / need else 0.0
                }
                track.energy = (track.energy - need).coerceAtLeast(minOf(track.energy, reserve))
            }
            track.soc += track.energy / capacityKwh * 100.0
        }
        while (t < end) {
            calendar.timeInMillis = t
            val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
            val tomorrow = calendar.get(java.util.Calendar.DAY_OF_YEAR) != today
            calendar.set(java.util.Calendar.MINUTE, 0); calendar.set(java.util.Calendar.SECOND, 0); calendar.set(java.util.Calendar.MILLISECOND, 0)
            calendar.add(java.util.Calendar.HOUR_OF_DAY, 1)
            val stepEnd = minOf(calendar.timeInMillis, end)
            val hours = (stepEnd - t) / 3_600_000.0
            val known = house.hourly[hour]?.first?.coerceAtLeast(0.0)
            if (known == null) missing++
            val pvW = (pv.hourly[hour]?.first ?: 0.0).coerceAtLeast(0.0) * (if (tomorrow && pvScale != null) pvScale else 1.0)
            step(typical, known ?: typicalHouse, pvW, hours)
            // Осторожно: неизвестный час — наибольший известный расход и без солнца.
            step(cautious, known ?: cautiousHouse, if (known == null) 0.0 else pvW, hours)
            elapsed += hours
            t = stepEnd
        }
        return Result(typical.soc, cautious.soc, typical.soc.min(), cautious.soc.min(), typical.toReserve, cautious.toReserve,
            typical.deficit, cautious.deficit, elapsed, house.days, now, gridAvailable, missing, pvScale != null, typical.unserved)
    }

    /** Конец «ночи» — ближайшее утро ([morningHour]:00 в поясе HA); null — сейчас утренний час: ночной прогноз не нужен. */
    fun morning(now: Long, zone: java.util.TimeZone, morningHour: Int): Long? {
        val c = java.util.Calendar.getInstance(zone).apply { timeInMillis = now }
        if (c.get(java.util.Calendar.HOUR_OF_DAY) == morningHour) return null
        c.set(java.util.Calendar.MINUTE, 0); c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
        if (c.get(java.util.Calendar.HOUR_OF_DAY) > morningHour) c.add(java.util.Calendar.DAY_OF_MONTH, 1)
        c.set(java.util.Calendar.HOUR_OF_DAY, morningHour)
        return c.timeInMillis
    }

    /** Часов до ближайшего «утра» ([morningHour]); не меньше одного. Прежний расчёт по целым часам — для совместимости. */
    fun hoursToMorning(hour: Int, morningHour: Int): Int = ((morningHour - hour + 24) % 24).let { if (it == 0) 24 else it }

    /** Короткие советы по состоянию и прогнозу. Только слова: ни одна рекомендация сама ничего не переключает. */
    fun advice(state: EnergyState, config: EnergyConfig, night: Result?, tomorrowPvKwh: Double?): List<String> {
        val out = ArrayList<String>()
        val soc = state.battery.soc.live
        if (state.grid.status == EnergyState.GridStatus.ABSENT) {
            if (night?.reserveShort == true) out += "Сети нет, и заряда может не хватить до утра: резерв ${night.reserveInHours?.let { "через " + EnergyText.about(it * 3_600) } ?: "скоро"}. Выключите всё необязательное."
            else if (state.battery.direction == EnergyState.Direction.DISCHARGE && state.battery.estimate.etaSeconds != null)
                out += "Сети нет. До резерва ${EnergyText.about(state.battery.estimate.etaSeconds)} при нынешнем расходе."
        } else if (state.grid.status == EnergyState.GridStatus.PRESENT || state.grid.status == EnergyState.GridStatus.FAULTY) {
            if (soc != null && soc < config.battery.reservePct) out += "Заряд ниже резерва (${EnergyText.percent(soc)}): пока есть сеть, батарею стоит зарядить."
            if (config.smart.tariffNight > 0 && config.smart.tariffNight < config.smart.tariffDay && soc != null && soc < config.battery.targetPct - 20 &&
                tomorrowPvKwh != null && tomorrowPvKwh < config.capacityKwh * (config.battery.targetPct - soc) / 100.0)
                out += "Завтра солнца ожидается мало (${EnergyText.kwh(tomorrowPvKwh)}): выгоднее зарядить батарею ночью по дешёвому тарифу."
        }
        state.inverter.loadPct?.takeIf { it >= 80 }?.let { out += "Инвертор загружен на ${EnergyText.number(it, 0)}%: не включайте сейчас мощные приборы." }
        if (state.conflicts.isNotEmpty()) out += "Датчики показывают разное: ${state.conflicts.first()}. Проверьте их в «Диагностике»."
        return out
    }
}
