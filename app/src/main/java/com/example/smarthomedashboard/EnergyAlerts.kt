package com.example.smarthomedashboard

/**
 * Оповещения «Энергоцентра» (docs/energy-center.md, «Оповещения»). Чистая логика с часами снаружи.
 *
 * - На картинке и в журнале событие видно сразу; звук, голос и телефон — после задержки правила ([EnergyAlertRule.delaySec]).
 * - Первое показание после запуска ничего не «объявляет»: уже идущая авария записывается в журнал один раз, без звука.
 * - Неизвестное — не событие: недоступный датчик сети не даёт «сеть пропала», возврат данных — не «сеть вернулась».
 * - Пороги — с запасом на возврат (гистерезис), повтор — по правилу; в тихие часы звучит только разрешённое на ночь.
 */
internal class EnergyAlertEngine {
    class Fired(val event: EnergyEvent, val title: String, val phrase: String, val detail: String,
                /** Записать в журнал (начало или конец события). */ val journal: Boolean,
                /** Событие готово к доставке, решение о звуке принимает панель. */ val audioDue: Boolean, val push: Boolean,
                val recovery: Boolean = false, val startup: Boolean = false)

    private class Track {
        var active: Boolean? = null
        var since = 0L
        var announced = false
        var repeatedAt = 0L
    }

    private val tracks = HashMap<EnergyEvent, Track>()
    private var primed = false
    private var gridBackSince: Long? = null
    private var gridBackPending = false

    /** [now] — монотонные мс; [quiet] — сейчас тихие часы. */
    fun evaluate(state: EnergyState, config: EnergyConfig, cellDeltaMv: Double?, reserveShort: Boolean?, now: Long, quiet: Boolean, batteryLowPercent: Int? = null): List<Fired> {
        if (state.demo) return emptyList()
        val out = ArrayList<Fired>()
        val alerts = config.alerts
        fun level(event: EnergyEvent, active: Boolean?, title: String, phrase: String, detail: String = "", recoverTitle: String? = null) {
            val rule = alerts.rule(event)
            val track = tracks.getOrPut(event) { Track() }
            if (active == null) return                       // неизвестно — состояние не меняется
            val was = track.active
            if (was != active) {
                track.active = active
                track.since = now
                track.announced = false
                track.repeatedAt = 0L
                if (!primed || was == null) {
                    // Запуск или первое известное значение: идущее событие — в журнал один раз, без звука.
                    if (active) {
                        out += Fired(event, title, phrase, detail, journal = true, audioDue = false, push = false, startup = true)
                        track.announced = true
                        track.repeatedAt = now
                    }
                    return
                }
                if (active) out += Fired(event, title, phrase, detail, journal = true, audioDue = false, push = false)
                else if (recoverTitle != null) out += Fired(event, recoverTitle, "", "", journal = true, audioDue = false, push = false, recovery = true)
            }
            if (!active) return
            val phoneAllowed = !quiet || rule.sendToPhoneAtNight
            if (!track.announced && now - track.since >= rule.delaySec * 1_000L) {
                track.announced = true
                track.repeatedAt = now
                // Телефон в тихие часы — как звук: только если правило разрешено ночью (EC-AUD-031).
                out += Fired(event, title, phrase, detail, journal = false, audioDue = true, push = rule.sendToPhone && phoneAllowed)
            } else if (track.announced && rule.repeatMin > 0 && now - track.repeatedAt >= rule.repeatMin * 60_000L) {
                track.repeatedAt = now
                out += Fired(event, title, phrase, detail, journal = false, audioDue = true, push = false)
            }
        }
        /** Порог с запасом на возврат: сработало — держится, пока значение не уйдёт от порога на [margin]. */
        fun beyond(event: EnergyEvent, value: Double?, above: Boolean, margin: Double): Boolean? {
            value ?: return null
            val threshold = alerts.rule(event).threshold ?: event.threshold ?: return null
            val was = tracks[event]?.active == true
            return if (above) value >= (if (was) threshold - margin else threshold) else value <= (if (was) threshold + margin else threshold)
        }

        val grid = state.grid.status
        val gridLost: Boolean? = when (grid) {
            EnergyState.GridStatus.ABSENT -> true
            EnergyState.GridStatus.PRESENT, EnergyState.GridStatus.FAULTY -> false
            EnergyState.GridStatus.UNKNOWN -> null
        }
        val wasLost = tracks[EnergyEvent.GRID_LOST]?.active == true
        level(EnergyEvent.GRID_LOST, gridLost, "Внешняя сеть пропала", "Внимание. Внешняя сеть пропала." +
            (if (state.flows.battery.active && state.flows.battery.inward) " Дом работает от батареи." else ""), state.hint, recoverTitle = "Внешняя сеть вернулась")
        // «Сеть вернулась» звучит только если до этого мы сами видели, что её нет, — после своей задержки и по тихим часам,
        // как остальные события (EC-AUD-031). Пропала снова до конца задержки — «вернулась» не объявляется.
        // Выдержка идёт только пока сеть подтверждённо есть: статус стал неизвестным — отсчёт заново с её подтверждения.
        if (primed && wasLost && gridLost == false) { gridBackPending = true; gridBackSince = now }
        when (gridLost) {
            true -> { gridBackPending = false; gridBackSince = null }
            null -> gridBackSince = null
            false -> if (gridBackPending && gridBackSince == null) gridBackSince = now
        }
        gridBackSince?.let { since ->
            val rule = alerts.rule(EnergyEvent.GRID_BACK)
            if (now - since >= rule.delaySec * 1_000L) {
                gridBackSince = null; gridBackPending = false
                val phoneAllowed = !quiet || rule.sendToPhoneAtNight
                out += Fired(EnergyEvent.GRID_BACK, "Внешняя сеть вернулась", "Внешняя сеть появилась.", "", journal = false,
                    audioDue = true, push = rule.sendToPhone && phoneAllowed)
            }
        }
        level(EnergyEvent.GRID_QUALITY, if (grid == EnergyState.GridStatus.UNKNOWN) null else grid == EnergyState.GridStatus.FAULTY,
            "Сеть вне нормы", "Внимание. Сеть неисправна. ${speak(state.grid.reason)}.", state.grid.reason, recoverTitle = "Сеть снова в норме")
        val soc = state.battery.soc.live
        val lowSoc = if (batteryLowPercent == null) beyond(EnergyEvent.SOC_LOW, soc, above = false, margin = 3.0)
            else soc?.let { VoiceAlertSettings.batteryIsLow(it, batteryLowPercent, wasLow = active(EnergyEvent.SOC_LOW)) }
        level(EnergyEvent.SOC_LOW, lowSoc, "Низкий заряд АКБ",
            "Низкий заряд батареи: ${soc?.toInt()} процентов.", EnergyText.percent(soc), recoverTitle = "Заряд АКБ восстановился")
        level(EnergyEvent.SOC_CRITICAL, beyond(EnergyEvent.SOC_CRITICAL, soc, above = false, margin = 2.0), "Критически низкий заряд АКБ",
            "Внимание. Батарея почти разряжена: ${soc?.toInt()} процентов.", EnergyText.percent(soc))
        val load = state.inverter.loadPct
        level(EnergyEvent.OVERLOAD, beyond(EnergyEvent.OVERLOAD, load, above = true, margin = 5.0), "Перегрузка инвертора",
            "Внимание. Инвертор перегружен. Выключите мощные приборы.", load?.let { "${EnergyText.number(it, 0)}% номинала" }.orEmpty(), recoverTitle = "Перегрузка снята")
        val invT = state.inverter.temperature.live
        level(EnergyEvent.INV_HOT, beyond(EnergyEvent.INV_HOT, invT, above = true, margin = 3.0), "Перегрев инвертора",
            "Внимание. Инвертор перегрелся. Снизьте нагрузку.", EnergyText.celsius(invT), recoverTitle = "Инвертор остыл")
        val batT = state.battery.blocks.mapNotNull { it.temperature.live }.maxOrNull()
        level(EnergyEvent.BAT_HOT, beyond(EnergyEvent.BAT_HOT, batT, above = true, margin = 3.0), "Перегрев АКБ",
            "Внимание. Батарея перегрелась.", EnergyText.celsius(batT), recoverTitle = "АКБ остыла")
        level(EnergyEvent.CELL_IMBALANCE, beyond(EnergyEvent.CELL_IMBALANCE, cellDeltaMv, above = true, margin = 15.0), "Разбаланс ячеек АКБ",
            "Ячейки батареи разошлись по напряжению.", cellDeltaMv?.let { "${EnergyText.number(it, 0)} мВ" }.orEmpty(), recoverTitle = "Ячейки выровнялись")
        // Датчик аварии пропал — авария не «снята», а неизвестна (EC-AUD-030).
        val fault: Boolean? = when {
            state.link != EnergyState.Link.OK -> null
            state.inverter.fault != null -> true
            state.inverter.faultUnknown -> null
            else -> false
        }
        level(EnergyEvent.FAULT, fault, "Авария",
            "Внимание. Авария. ${speak(state.inverter.fault.orEmpty())}", state.inverter.fault.orEmpty(), recoverTitle = "Авария снята")
        // Нет связи с HA или пропали данные критичной роли при живой связи (EC-AUD-030).
        val offline = state.link == EnergyState.Link.OFFLINE
        level(EnergyEvent.DATA_LOST, if (state.link == EnergyState.Link.SYNCING) null else offline || state.dataGaps.isNotEmpty(),
            if (offline) "Нет связи с Home Assistant" else "Нет данных: " + state.dataGaps.joinToString(", ").take(120),
            if (offline) "Нет связи с домом. Данные энергосистемы не обновляются." else "Данные энергосистемы не обновляются.",
            state.dataGaps.joinToString(", ").take(200), recoverTitle = "Данные энергосистемы снова поступают")
        level(EnergyEvent.RESERVE_SHORT, reserveShort, "Резерва может не хватить до утра", "Заряда батареи может не хватить до утра.", "")
        val trouble = state.backups + state.conflicts.map { "$it (расхождение)" }
        level(EnergyEvent.SOURCE_SWITCH, if (state.link != EnergyState.Link.OK) null else trouble.isNotEmpty(), "Датчик заменён резервным или расходится",
            "Источник данных Энергоцентра изменился.", trouble.joinToString(", ").take(200), recoverTitle = "Основные датчики снова в работе")
        level(EnergyEvent.HOUSE_DARK, state.house.powered?.let { !it }, "Дом обесточен", "Внимание. Дом остался без электричества.", state.hint,
            recoverTitle = "Питание дома восстановлено")
        primed = true
        return out
    }

    /** Событие активно сейчас (для отметки на вкладках). */
    fun active(event: EnergyEvent) = tracks[event]?.active == true
    val activeEvents: List<EnergyEvent> get() = tracks.filter { it.value.active == true }.keys.sortedBy { it.ordinal }

    fun reset() { tracks.clear(); primed = false; gridBackSince = null; gridBackPending = false }

    private fun speak(text: String) = text.replace(" В", " вольт").replace(" Гц", " герц").replace(":", ",").trim().trimEnd('.')

    companion object {
        /** То же событие у старых плиток: общий «кулдаун» панели не даёт прозвучать ему дважды. */
        fun shared(event: EnergyEvent): AlertEvent? = when (event) {
            EnergyEvent.GRID_LOST -> AlertEvent.GRID_LOST
            EnergyEvent.GRID_BACK -> AlertEvent.GRID_RESTORED
            EnergyEvent.SOC_LOW -> AlertEvent.BATTERY_LOW
            EnergyEvent.OVERLOAD -> AlertEvent.INVERTER_OVERLOAD
            EnergyEvent.FAULT -> AlertEvent.INVERTER_FAULT
            else -> null
        }

        fun quiet(config: EnergyAlertConfig, hourOfDay: Int): Boolean = when {
            config.quietFromHour == config.quietToHour -> false
            config.quietFromHour < config.quietToHour -> hourOfDay in config.quietFromHour until config.quietToHour
            else -> hourOfDay >= config.quietFromHour || hourOfDay < config.quietToHour
        }
    }
}
