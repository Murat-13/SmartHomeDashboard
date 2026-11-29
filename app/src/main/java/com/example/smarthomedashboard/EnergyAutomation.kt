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
    class Due(val rule: EnergyRuleConfig, val control: EnergyControlConfig)

    private val firedAt = HashMap<String, Long>()

    /** Почему автоматика сейчас не действует; null — действует. */
    fun idleReason(config: EnergyConfig, state: EnergyState, instance: String?, device: String? = null): String? = when {
        config.demo.enabled || state.demo -> "демонстрация"
        config.smart.mode != EnergyConfig.SmartMode.AUTO -> "режим «${config.smart.mode.title}»"
        !config.smart.localExecutor -> "этот планшет не назначен исполнителем"
        instance == null -> "сервер Home Assistant ещё не определён"
        config.smart.armedInstance != instance -> "автоматика разрешалась для другого сервера Home Assistant"
        device != null && config.smart.armedDevice.isNotEmpty() && config.smart.armedDevice != device -> "автоматика разрешалась на другом планшете"
        state.link != EnergyState.Link.OK -> "нет связи с Home Assistant"
        state.conflicts.isNotEmpty() -> "датчики расходятся: ${state.conflicts.first()}"
        state.inverter.fault != null -> "авария"
        else -> null
    }

    /** Правила, которые пора выполнить сейчас. [wallNow] — часы (мс), [now] — монотонные мс. */
    fun due(config: EnergyConfig, state: EnergyState, instance: String?, now: Long, wallNow: Long,
            zone: java.util.TimeZone = java.util.TimeZone.getDefault(), device: String? = null): List<Due> {
        if (idleReason(config, state, instance, device) != null) return emptyList()
        val calendar = Calendar.getInstance(zone).apply { timeInMillis = wallNow }
        val minute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val weekday = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7   // 0 — понедельник
        val groups = HashSet<String>()
        return config.rules.filter { it.armed && it.executor == EnergyRuleConfig.Executor.LOCAL }.mapNotNull { rule ->
            val control = config.controls.firstOrNull { it.id == rule.controlId } ?: return@mapNotNull null
            if (!inWindow(rule, minute, weekday)) return@mapNotNull null
            if (rule.conditions.any { !holds(it, state) }) return@mapNotNull null
            val last = firedAt[rule.id]
            if (last != null && now - last < rule.cooldownMin * 60_000L) return@mapNotNull null
            // Два правила одной группы (режим, заряд…) одновременно не выполняются: первое по списку.
            if (!groups.add(control.kind.group)) return@mapNotNull null
            Due(rule, control)
        }
    }

    /** Правило выполнено (или попытка сделана): следующая — не раньше паузы правила. */
    fun fired(rule: EnergyRuleConfig, now: Long) { firedAt[rule.id] = now }

    fun forget(ruleIds: Set<String>) { firedAt.keys.retainAll(ruleIds) }

    companion object {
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

        /** Условие по живому показанию; неизвестное значение условие не выполняет. */
        fun holds(condition: EnergyRuleConfig.Condition, state: EnergyState): Boolean {
            val value: Double = when (condition.what) {
                EnergyRuleConfig.SOC -> state.battery.soc.live
                EnergyRuleConfig.PV -> state.pv.power.live
                EnergyRuleConfig.HOUSE -> state.house.power.live
                EnergyRuleConfig.GRID -> when (state.grid.status) {
                    EnergyState.GridStatus.PRESENT, EnergyState.GridStatus.FAULTY -> 1.0
                    EnergyState.GridStatus.ABSENT -> 0.0
                    EnergyState.GridStatus.UNKNOWN -> null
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
        }

        fun clock(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)
        val DAYS = listOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")

        /**
         * Текст автоматизации для Home Assistant (YAML): панель не умеет сама записывать автоматизации на сервер, поэтому
         * даёт готовый текст — его добавляют в HA вручную, а потом привязывают к правилу как `automation.*`.
         */
        fun yaml(rule: EnergyRuleConfig, control: EnergyControlConfig?, config: EnergyConfig): String = buildString {
            fun source(role: String) = config.role(role).sources.firstOrNull()?.entityId ?: "sensor.ВЫБЕРИТЕ_ДАТЧИК"
            append("# Энергоцентр: «").append(rule.name).append("». Добавьте в automations.yaml и проверьте сущности.\n")
            append("- id: energy_center_").append(rule.id.filter { it.isLetterOrDigit() || it == '_' }).append('\n')
            append("  alias: \"Энергоцентр: ").append(rule.name.replace("\"", "'")).append("\"\n")
            append("  mode: single\n")
            append("  trigger:\n")
            if (rule.fromMinute != rule.toMinute) append("    - platform: time\n      at: \"").append(clock(rule.fromMinute)).append(":00\"\n")
            rule.conditions.forEach { c ->
                when (c.what) {
                    EnergyRuleConfig.GRID -> append("    - platform: state\n      entity_id: ").append(source(EnergyRoles.GRID_PRESENT)).append("\n      to: \"").append(if (c.below) "off" else "on").append("\"\n")
                    else -> {
                        val role = when (c.what) { EnergyRuleConfig.SOC -> EnergyRoles.BAT_SOC; EnergyRuleConfig.PV -> EnergyRoles.PV_POWER; else -> EnergyRoles.HOUSE_POWER }
                        append("    - platform: numeric_state\n      entity_id: ").append(source(role)).append("\n      ").append(if (c.below) "below: " else "above: ")
                            .append(EnergyText.number(c.value, 0).replace(',', '.')).append('\n')
                    }
                }
            }
            append("  condition:\n")
            if (rule.fromMinute != rule.toMinute) append("    - condition: time\n      after: \"").append(clock(rule.fromMinute)).append(":00\"\n      before: \"").append(clock(rule.toMinute)).append(":00\"\n")
            rule.conditions.filter { it.what != EnergyRuleConfig.GRID }.forEach { c ->
                val role = when (c.what) { EnergyRuleConfig.SOC -> EnergyRoles.BAT_SOC; EnergyRuleConfig.PV -> EnergyRoles.PV_POWER; else -> EnergyRoles.HOUSE_POWER }
                append("    - condition: numeric_state\n      entity_id: ").append(source(role)).append("\n      ").append(if (c.below) "below: " else "above: ")
                    .append(EnergyText.number(c.value, 0).replace(',', '.')).append('\n')
            }
            append("  action:\n")
            val entity = control?.entityId?.ifBlank { null } ?: "select.ВЫБЕРИТЕ_СУЩНОСТЬ"
            when (entity.substringBefore('.')) {
                "select", "input_select" -> append("    - service: ").append(entity.substringBefore('.')).append(".select_option\n      target:\n        entity_id: ").append(entity)
                    .append("\n      data:\n        option: \"").append(rule.value).append("\"\n")
                "number", "input_number" -> append("    - service: ").append(entity.substringBefore('.')).append(".set_value\n      target:\n        entity_id: ").append(entity)
                    .append("\n      data:\n        value: ").append(rule.value.replace(',', '.')).append('\n')
                else -> append("    - service: homeassistant.turn_").append(if (rule.value == "off") "off" else "on").append("\n      target:\n        entity_id: ").append(entity).append('\n')
            }
        }
    }
}

/**
 * Прогноз «Энергоцентра» без облака: типичный профиль потребления и выработки по часам суток из собственной истории,
 * затем расчёт заряда АКБ час за часом. Это оценка, а не защита оборудования; при малой истории прогноза нет вовсе.
 */
internal object EnergyForecast {
    class Result(
        /** Заряд по часам вперёд, %: первый элемент — сейчас. */
        val soc: List<Double>,
        val minSoc: Double,
        /** Через сколько часов заряд дойдёт до резерва; null — не дойдёт за горизонт. */
        val hoursToReserve: Int?,
        /** Сколько энергии не хватит до резерва за горизонт, кВт·ч. */
        val deficitKwh: Double,
        val horizonHours: Int,
        /** Дней истории в профиле: меньше [MIN_DAYS] — прогноза нет. */
        val days: Int,
        val computedAt: Long,
        val gridAvailable: Boolean
    ) {
        val reserveShort get() = hoursToReserve != null
    }

    const val MIN_DAYS = 3

    /**
     * [house], [pv] — средняя мощность, Вт, по часам суток (0–23) с числом дней наблюдений. [startHour] — текущий час.
     * [gridAvailable] — сеть есть: дефицит тогда покрывает она, заряд ниже резерва не опускается.
     */
    fun simulate(socPct: Double, capacityKwh: Double, rules: EnergyConfig.BatteryRules, house: Map<Int, Pair<Double, Int>>, pv: Map<Int, Pair<Double, Int>>,
                 startHour: Int, horizonHours: Int, gridAvailable: Boolean, now: Long): Result? {
        if (capacityKwh <= 0 || socPct !in 0.0..100.0 || horizonHours <= 0) return null
        val days = house.values.minOfOrNull { it.second } ?: 0
        if (house.size < 20 || days < MIN_DAYS) return null
        var energy = capacityKwh * socPct / 100.0
        val reserve = capacityKwh * rules.reservePct / 100.0
        val soc = ArrayList<Double>(horizonHours + 1)
        soc += socPct
        var toReserve: Int? = null
        var deficit = 0.0
        for (i in 0 until horizonHours) {
            val hour = (startHour + i) % 24
            val load = (house[hour]?.first ?: continue).coerceAtLeast(0.0) / 1_000.0
            val sun = (pv[hour]?.first ?: 0.0).coerceAtLeast(0.0) / 1_000.0
            val net = sun - load   // кВт·ч за час: плюс — излишек, минус — нехватка
            if (net >= 0) energy = (energy + net * rules.etaCharge).coerceAtMost(capacityKwh * rules.targetPct / 100.0)
            else {
                val need = -net / rules.etaDischarge
                if (gridAvailable) { /* нехватку покрывает сеть — АКБ не трогаем */ }
                else {
                    val available = (energy - reserve).coerceAtLeast(0.0)
                    if (need > available) { deficit += (need - available) * rules.etaDischarge; if (toReserve == null) toReserve = i + 1 }
                    energy = (energy - need).coerceAtLeast(minOf(energy, reserve))
                }
            }
            soc += energy / capacityKwh * 100.0
        }
        return Result(soc, soc.min(), toReserve, deficit, horizonHours, days, now, gridAvailable)
    }

    /** Часов до ближайшего «утра» ([morningHour]); не меньше одного. */
    fun hoursToMorning(hour: Int, morningHour: Int): Int = ((morningHour - hour + 24) % 24).let { if (it == 0) 24 else it }

    /** Короткие советы по состоянию и прогнозу. Только слова: ни одна рекомендация сама ничего не переключает. */
    fun advice(state: EnergyState, config: EnergyConfig, night: Result?, tomorrowPvKwh: Double?): List<String> {
        val out = ArrayList<String>()
        val soc = state.battery.soc.live
        if (state.grid.status == EnergyState.GridStatus.ABSENT) {
            if (night?.reserveShort == true) out += "Сети нет, и заряда может не хватить до утра: резерв будет через ≈ ${night.hoursToReserve} ч. Выключите всё необязательное."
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
