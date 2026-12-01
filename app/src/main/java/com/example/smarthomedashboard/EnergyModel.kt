package com.example.smarthomedashboard

import kotlin.math.abs

/** Что видно на плитке «Энергоцентр» в один момент. Только данные: без Views, времени и Android. */
internal data class EnergyState(
    val demo: Boolean,
    val link: Link,
    val grid: Grid,
    val pv: Pv,
    val battery: Bat,
    val house: House,
    val inverter: Inv,
    val flows: Flows,
    /** Остаток баланса, Вт: солнце + сеть − заряд АКБ − дом. Потери, собственное потребление и погрешность датчиков. */
    val balanceW: Double?,
    val hint: String,
    val sky: Sky,
    /** Источники, работающие сейчас с резерва или расходящиеся: для диагностики и блокировки автоматики. */
    val backups: List<String>,
    val conflicts: List<String>,
    /** Критичные роли без пригодного значения при живой связи с HA (недоступно, устарело, не подтверждено, ошибка). */
    val dataGaps: List<String> = emptyList(),
    /** Настроенные показания с замечанием — для сводки «Данные» (подробно — во вкладке «Диагностика»). */
    val attention: List<String> = emptyList()
) {
    enum class Link(val title: String?) { OK(null), SYNCING("Синхронизация с Home Assistant…"), OFFLINE("Нет связи с Home Assistant") }
    enum class GridStatus(val title: String) { PRESENT("СЕТЬ ЕСТЬ"), ABSENT("СЕТИ НЕТ"), FAULTY("СЕТЬ НЕИСПРАВНА"), UNKNOWN("НЕТ ДАННЫХ") }
    enum class Level { OK, WARN, CRIT }
    enum class Direction(val title: String) { CHARGE("Заряд"), DISCHARGE("Разряд"), IDLE("Ожидание"), UNKNOWN("Нет данных") }
    enum class Light { ON, OFF, UNKNOWN, UNSET }

    data class Phase(val index: Int, val voltage: EnergyMeasure, val power: EnergyMeasure, val current: EnergyMeasure, val present: Boolean?, val level: Level)

    data class Grid(
        val status: GridStatus,
        val level: Level,
        /** Причина, если сеть неисправна или данных нет: «Низкое напряжение 182 В». */
        val reason: String,
        val power: EnergyMeasure,
        val voltage: EnergyMeasure,
        val voltageLabel: String,
        val frequency: EnergyMeasure,
        val phases: List<Phase>,
        /** Переменное напряжение сети подтверждено (волна на проводе); null — неизвестно. */
        val ac: Boolean?,
        /** Начало текущего отключения, мс по часам (UTC); null — неизвестно или сеть есть. */
        val outageSince: Long?,
        val outageText: String
    ) {
        /** Надпись: предупреждение — сеть есть (причина в подписи), «неисправна» — только авария. */
        val title: String get() = if (status == GridStatus.FAULTY && level == Level.WARN) GridStatus.PRESENT.title else status.title
    }

    data class Channel(val index: Int, val power: EnergyMeasure, val voltage: EnergyMeasure, val current: EnergyMeasure)
    data class Pv(val power: EnergyMeasure, val channels: List<Channel>, /** Сколько входов дали мощность в сумму; меньше [total] — итог частичный. */ val covered: Int, val total: Int)

    data class Block(val index: Int, val name: String, val soc: EnergyMeasure, val power: EnergyMeasure, val voltage: EnergyMeasure,
                     val current: EnergyMeasure, val temperature: EnergyMeasure, val capacityKwh: Double)

    data class Bat(
        val soc: EnergyMeasure,
        val power: EnergyMeasure,
        val voltage: EnergyMeasure,
        val direction: Direction,
        val estimate: EnergyBatteryEstimate,
        val reservePct: Double,
        val targetPct: Double,
        val label: String,
        val blocks: List<Block>,
        /** Разброс напряжений ячеек, мВ (наибольший по блокам); null — данных нет. */
        val cellDeltaMv: Double? = null,
        /** Порог оповещения «Разбаланс ячеек», мВ: выше — показать предупреждением. */
        val cellLimitMv: Double = 100.0
    )

    data class House(val power: EnergyMeasure, val voltage: EnergyMeasure, val frequency: EnergyMeasure,
                     /** Дом под напряжением; null — неизвестно (0 Вт потребления — не признак отключения). */
                     val powered: Boolean?, val light: Light, /** Подтверждённый ручной байпас в обход инвертора. */ val bypass: Boolean)

    data class Inv(val name: String, val model: String, val modeRaw: String?, val mode: String, val online: Boolean?,
                   val fault: String?, val warning: String?, val loadPct: Double?, val temperature: EnergyMeasure,
                   /** Датчик аварии инвертора или BMS выбран, но значения нет: «аварии нет» не утверждается (EC-AUD-030). */
                   val faultUnknown: Boolean = false,
                   /** Выбран хотя бы один датчик аварии инвертора или BMS: без него «аварии нет» не подтверждено (EC-REV-002). */
                   val faultWatched: Boolean = false)

    /** Поток по проводу: [watts] ≥ 0; [inward] — к инвертору (для дома — от инвертора к дому). Неподтверждённый поток не активен. */
    data class Flow(val active: Boolean = false, val watts: Double = 0.0, val inward: Boolean = true)
    data class Flows(val pv: Flow, val grid: Flow, val battery: Flow, val house: Flow, /** Сеть → дом в обход инвертора. */ val bypass: Flow,
                     val gridWave: Boolean, val houseWave: Boolean)

    enum class Daylight { DAY, NIGHT, DAWN, DUSK, UNKNOWN }
    enum class Weather { CLEAR, PARTLY, CLOUDY, RAIN, SNOW, STORM, FOG, UNKNOWN }
    data class Sky(val daylight: Daylight, val weather: Weather, val known: Boolean)
}

/** Память одной энергосистемы между пересчётами: источники, сеть, сглаженная мощность АКБ. Только главный поток. */
internal class EnergyMemory {
    val sources = EnergySourceMemory()
    val gridTracker = EnergyGridTracker()
    val batteryAverage = EnergyPowerAverage()
    /** Что делала система с последнего изменения заряда — по записанной истории ([EnergyHub]); ключ — номер АКБ. */
    var socEvidence: Map<Int, EnergySocEvidence> = emptyMap()
    /** Оценка энергии АКБ с обучением (её ведёт [EnergyHub]); null — считается по заряду и паспортной ёмкости. */
    var estimator: ((socPct: Double?, averageW: Double?, idleW: Double) -> EnergyBatteryEstimate?)? = null

    /**
     * Копия для показа: плитка считает состояние по ней, не трогая память системы — выдержки, гистерезис и среднее
     * мощности меняет только [EnergyHub.process] (EC-AUD-033).
     */
    fun copy(): EnergyMemory = EnergyMemory().also { c ->
        c.sources.restore(sources)
        c.gridTracker.restore(gridTracker)
        c.batteryAverage.restore(batteryAverage)
        c.estimator = estimator
        c.socEvidence = socEvidence
    }

    /** Всё забыть: другой сервер, другие датчики или топология. */
    fun reset() { sources.clear(); gridTracker.reset(); batteryAverage.reset(); socEvidence = emptyMap() }
}

/**
 * Записанная история системы за [fromWall, toWall): нарастающий итог энергии АКБ (заряд − разряд) уходил от начала самое
 * большее на [kwh] кВт·ч (размах), показания её мощности
 * покрывали [coveredMs] мс; сети не было [gridAbsentMs] мс; напряжение АКБ было от [vMin] до [vMax] В (null — не писалось).
 */
internal data class EnergySocEvidence(val fromWall: Long, val toWall: Long, val kwh: Double, val coveredMs: Long,
                                      val gridAbsentMs: Long = 0L, val vMin: Double? = null, val vMax: Double? = null,
                                      /** Явная работа АКБ по балансу инвертора (сеть + солнце − дом), кВт·ч, и сколько минут баланс известен, мс. */
                                      val balanceKwh: Double = 0.0, val balanceMs: Long = 0L)

/** Подтверждённое состояние сети: пропажа — сразу, возврат — после выдержки; начало отключения. */
internal class EnergyGridTracker {
    var status: EnergyState.GridStatus? = null
        private set
    var level = EnergyState.Level.OK
        private set
    /** Начало отключения по часам (UTC, мс); null — неизвестно. */
    var outageSince: Long? = null
    private var returnSince: Long? = null
    /** Время следующей проверки выдержки (как [now] в [update]); null — ждать нечего. */
    var nextCheckAt: Long? = null
        private set

    fun restore(other: EnergyGridTracker) {
        status = other.status; level = other.level; outageSince = other.outageSince; returnSince = other.returnSince; nextCheckAt = other.nextCheckAt
    }

    fun reset() { status = null; level = EnergyState.Level.OK; outageSince = null; returnSince = null; nextCheckAt = null }

    fun update(raw: EnergyState.GridStatus, now: Long, wallNow: Long, confirmMs: Long): EnergyState.GridStatus {
        val previous = status
        nextCheckAt = null
        val returning = raw == EnergyState.GridStatus.PRESENT || raw == EnergyState.GridStatus.FAULTY
        var next = raw
        if (previous == EnergyState.GridStatus.ABSENT && returning) {
            val since = returnSince ?: now.also { returnSince = it }
            if (now - since < confirmMs) { next = EnergyState.GridStatus.ABSENT; nextCheckAt = since + confirmMs }
        } else returnSince = null
        if (next == EnergyState.GridStatus.ABSENT) {
            // Отключение увидели сами — время известно. Если сети нет с первого же показания, начало неизвестно.
            if (previous != EnergyState.GridStatus.ABSENT && previous != null && previous != EnergyState.GridStatus.UNKNOWN && outageSince == null) outageSince = wallNow
        } else if (returning) { outageSince = null; returnSince = null }
        status = next
        return next
    }

    /** Уровень с гистерезисом: хуже — сразу, лучше — когда значение ушло от границы на запас. */
    fun level(raw: EnergyState.Level, relaxed: EnergyState.Level): EnergyState.Level {
        level = if (raw.ordinal >= level.ordinal) raw else relaxed.coerceAtLeast(raw)
        return level
    }
}

/** Средняя мощность АКБ за последние минуты — для оценки времени. Заряд и разряд не смешиваются. */
internal class EnergyPowerAverage(private val windowMs: Long = 180_000L) {
    private var value: Double? = null
    private var at = 0L
    private var since = 0L

    fun update(watts: Double?, now: Long): Double? {
        if (watts == null || !watts.isFinite()) { value = null; return null }
        val current = value
        if (current == null || (current > 0) != (watts > 0) || now < at) { value = watts; at = now; since = now; return watts }
        val dt = (now - at).coerceAtLeast(0L)
        val k = (dt.toDouble() / windowMs).coerceIn(0.0, 1.0)
        value = current + (watts - current) * k
        at = now
        return value
    }

    val current get() = value
    fun reset() { value = null }
    fun restore(other: EnergyPowerAverage) { value = other.value; at = other.at; since = other.since }
}

/** Чистый расчёт [EnergyState] из показаний. Отсутствующее и недостоверное остаётся неизвестным, а не нулём. */
internal object EnergyModel {
    /** [now] — монотонные мс (для выдержек), [wallNow] — часы UTC (для начала отключения). */
    fun compute(config: EnergyConfig, tele: EnergyTelemetry, memory: EnergyMemory, now: Long, wallNow: Long, demo: Boolean = false,
                source: EnergyInputs? = null): EnergyState {
        val idle = config.battery.idleW
        val link = when {
            !tele.connected -> EnergyState.Link.OFFLINE
            !tele.synced -> EnergyState.Link.SYNCING
            else -> EnergyState.Link.OK
        }
        val grid = grid(config, tele, memory.gridTracker, now, wallNow)
        val pv = pv(config, tele)
        val house = house(config, tele, idle)
        val battery = battery(config, tele, memory, now, wallNow, idle, grid.status).copy(cellDeltaMv = cellDelta(config, source, tele),
            cellLimitMv = config.alerts.rule(EnergyEvent.CELL_IMBALANCE).threshold ?: EnergyEvent.CELL_IMBALANCE.threshold ?: 100.0)
        val inverter = inverter(config, tele, house)

        fun flow(m: EnergyMeasure, allowed: Boolean = true): EnergyState.Flow {
            val w = m.live ?: m.number?.takeIf { m.quality == EnergyQuality.ESTIMATED }
            return if (!allowed || w == null || abs(w) <= idle) EnergyState.Flow() else EnergyState.Flow(true, abs(w), w > 0)
        }
        val gridAllowed = grid.status == EnergyState.GridStatus.PRESENT || grid.status == EnergyState.GridStatus.FAULTY
        val pvFlow = flow(pv.power).let { if (it.active && !it.inward) EnergyState.Flow() else it }
        val batteryFlow = flow(battery.power).let { it.copy(inward = !it.inward) }  // разряд — к инвертору
        val houseAllowed = house.powered != false
        val gridFlow = flow(grid.power, gridAllowed)
        // Подтверждённый ручной байпас: дом питается от сети мимо инвертора — выход инвертора домом не считается.
        val flows = if (house.bypass) EnergyState.Flows(pvFlow, EnergyState.Flow(), batteryFlow, EnergyState.Flow(),
            flow(house.power, houseAllowed && gridAllowed).copy(inward = true), grid.ac == true, house.powered == true)
        else EnergyState.Flows(pvFlow, gridFlow, batteryFlow, flow(house.power, houseAllowed).copy(inward = true), EnergyState.Flow(),
            grid.ac == true, house.powered == true)

        val balance = run {
            val p = pv.power.live ?: return@run null
            val g = grid.power.live ?: return@run null
            val b = battery.power.live ?: return@run null
            val h = house.power.live ?: return@run null
            if (house.bypass) null else EnergyMath.balance(p, g, b, h)
        }
        val defs = config.catalog().associateBy { it.id }
        val backups = tele.all.filter { it.value.backup }.keys.map { defs[it]?.label ?: it }
        val conflicts = tele.all.filter { it.value.conflict }.keys.map { defs[it]?.label ?: it } +
            cellOrderProblems(config, tele) + duplicateChannels(pv)
        val gaps = if (link != EnergyState.Link.OK) emptyList() else CRITICAL.flatMap { base ->
            config.catalog().filter { it.id == base || (base.startsWith("bat_") && it.id.matches(Regex("bat\\d+_" + base.removePrefix("bat_")))) }
        }.mapNotNull { def ->
            val m = tele.of(def.id)
            // «Не подтверждено» — не потеря данных: число могло просто не меняться (ночью, в покое).
            def.label.takeIf { m.configured && (m.quality == EnergyQuality.UNAVAILABLE || m.quality == EnergyQuality.STALE || m.quality == EnergyQuality.INVALID) }
        }
        // Настроенные показания с замечанием (не подтверждено, неверное, устарело, недоступно) — для сводки «Данные».
        val attention = tele.all.filter { (id, m) -> m.configured && defs.containsKey(id) && m.quality != EnergyQuality.VALID &&
            m.quality != EnergyQuality.ESTIMATED && m.quality != EnergyQuality.PARTIAL && m.quality != EnergyQuality.MANUAL }.keys.map { defs[it]?.label ?: it }
        return EnergyState(demo, link, grid, pv, battery, house, inverter, flows, balance,
            hint(link, grid, house, battery, inverter, flows), sky(tele), backups, conflicts, gaps, attention = attention)
    }

    /** Роли, без которых нельзя судить о системе: их потеря при живой связи — событие «нет данных». */
    private val CRITICAL = listOf(EnergyRoles.BAT_SOC, EnergyRoles.BAT_POWER, EnergyRoles.GRID_PRESENT, EnergyRoles.GRID_VOLTAGE,
        EnergyRoles.GRID_POWER, EnergyRoles.HOUSE_POWER, EnergyRoles.INV_FAULT, EnergyRoles.BAT_FAULT)

    /** «Минимум ячейки» больше «максимума» — датчики перепутаны или врут; разброс по ним не считается. */
    private fun cellOrderProblems(config: EnergyConfig, tele: EnergyTelemetry): List<String> = config.batteries.indices.mapNotNull { i ->
        val lo = tele.of(EnergyRoles.bat(i + 1, "cell_min")).live
        val hi = tele.of(EnergyRoles.bat(i + 1, "cell_max")).live
        if (lo != null && hi != null && lo > hi) "${config.batteries[i].name}: минимум ячейки больше максимума" else null
    }

    /** Два входа солнца на одном датчике — одна физическая точка, в сумму идёт один раз. */
    private fun duplicateChannels(pv: EnergyState.Pv): List<String> {
        val ids = pv.channels.mapNotNull { c -> c.power.entityId.takeIf { it.isNotBlank() } }
        return ids.groupBy { it }.filter { it.value.size > 1 }.keys.map { "Входы солнца на одном датчике: $it" }
    }

    // ---- Сеть ----

    private fun grid(config: EnergyConfig, tele: EnergyTelemetry, tracker: EnergyGridTracker, now: Long, wallNow: Long): EnergyState.Grid {
        val rules = config.grid
        val presence = tele.of(EnergyRoles.GRID_PRESENT)
        val frequency = tele.of(EnergyRoles.GRID_FREQUENCY)
        val phases = (1..config.gridPhases).map { p ->
            val v = tele.of(EnergyRoles.phase(EnergyRoles.GRID_VOLTAGE, p))
            val live = v.live
            EnergyState.Phase(p, v, tele.of(if (config.gridPhases == 3) EnergyRoles.phasePower(p) else EnergyRoles.GRID_POWER),
                tele.of(EnergyRoles.phase(EnergyRoles.GRID_CURRENT, p)), live?.let { it >= rules.absentBelowV }, voltageLevel(live, rules, 0.0))
        }
        val totalPower = tele.of(EnergyRoles.GRID_POWER).takeIf { it.configured } ?: if (config.gridPhases == 3) {
            val parts = phases.map { it.power }
            val live = parts.mapNotNull { it.live }
            when {
                parts.none { it.configured } -> EnergyMeasure.NONE
                live.isEmpty() -> parts.first { it.configured }
                else -> EnergyMeasure.calc(live.sum(), partial = live.size < parts.size, reason = "сумма ${live.size} из ${parts.size} фаз")
                    .let { if (live.size == parts.size) it.copy(quality = EnergyQuality.VALID) else it }
            }
        } else EnergyMeasure.NONE

        // Наличие сети: отдельный датчик, иначе напряжение. Мощность 0 Вт ничего не говорит. Недоступный датчик — «нет данных».
        val known = phases.filter { it.present != null }
        var reason = ""
        var rawLevel = EnergyState.Level.OK
        var relaxed = EnergyState.Level.OK
        val rawStatus: EnergyState.GridStatus = when {
            presence.live != null -> if (presence.live == 0.0) EnergyState.GridStatus.ABSENT else EnergyState.GridStatus.PRESENT
            known.isEmpty() -> EnergyState.GridStatus.UNKNOWN
            known.none { it.present == true } && known.size == phases.size -> EnergyState.GridStatus.ABSENT
            known.none { it.present == true } -> EnergyState.GridStatus.UNKNOWN
            else -> EnergyState.GridStatus.PRESENT
        }
        if (rawStatus == EnergyState.GridStatus.UNKNOWN) {
            reason = when {
                !tele.connected -> "нет связи с Home Assistant"
                !presence.configured && phases.none { it.voltage.configured } -> "не выбран датчик сети"
                else -> (presence.takeIf { it.configured } ?: phases.first { it.voltage.configured }.voltage).reason.ifBlank { "датчик сети не отвечает" }
            }
        }
        if (rawStatus == EnergyState.GridStatus.PRESENT) {
            val lost = phases.filter { it.present == false }
            if (lost.isNotEmpty()) {
                rawLevel = EnergyState.Level.CRIT; relaxed = EnergyState.Level.CRIT
                reason = "Нет фазы " + lost.joinToString(", ") { "L${it.index}" }
            } else {
                phases.forEach { phase ->
                    val v = phase.voltage.live ?: return@forEach
                    val level = voltageLevel(v, rules, 0.0)
                    val calm = voltageLevel(v, rules, rules.hysteresisV)
                    if (level.ordinal > rawLevel.ordinal) {
                        rawLevel = level
                        val name = if (config.gridPhases == 3) " L${phase.index}" else ""
                        reason = (if (v < rules.nominalV) "Низкое напряжение" else "Высокое напряжение") + "$name: ${EnergyText.volts(v)}"
                    }
                    if (calm.ordinal > relaxed.ordinal) relaxed = calm
                }
                frequency.live?.let { hz ->
                    val off = abs(hz - rules.nominalHz)
                    val level = if (off >= rules.critHz) EnergyState.Level.CRIT else if (off >= rules.warnHz) EnergyState.Level.WARN else EnergyState.Level.OK
                    val calm = if (off >= rules.critHz - 0.1) EnergyState.Level.CRIT else if (off >= rules.warnHz - 0.1) EnergyState.Level.WARN else EnergyState.Level.OK
                    if (level.ordinal > rawLevel.ordinal) { rawLevel = level; reason = "Частота ${EnergyText.hertz(hz)}" }
                    if (calm.ordinal > relaxed.ordinal) relaxed = calm
                }
                val unknownPhases = phases.filter { it.present == null && it.voltage.configured }
                if (reason.isEmpty() && unknownPhases.isNotEmpty() && config.gridPhases == 3) reason = "Нет данных: " + unknownPhases.joinToString(", ") { "L${it.index}" }
            }
        }
        val level = if (rawStatus == EnergyState.GridStatus.PRESENT) tracker.level(rawLevel, relaxed) else tracker.level(EnergyState.Level.OK, EnergyState.Level.OK)
        val faulty = rawStatus == EnergyState.GridStatus.PRESENT && level != EnergyState.Level.OK
        val status = tracker.update(if (faulty) EnergyState.GridStatus.FAULTY else rawStatus, now, wallNow, rules.returnConfirmSec * 1_000L)
        if (status == EnergyState.GridStatus.ABSENT && rawStatus != EnergyState.GridStatus.ABSENT) reason = "Сеть возвращается — проверяю"
        val outage = if (status == EnergyState.GridStatus.ABSENT) tracker.outageSince else null
        val outageText = when {
            status != EnergyState.GridStatus.ABSENT -> ""
            outage == null -> "Начало отключения неизвестно"
            else -> "Нет " + EnergyText.lasting(wallNow - outage)
        }
        val voltage = phases.first().voltage
        val label = if (config.gridPhases == 3) {
            val live = phases.mapNotNull { it.voltage.live }
            when {
                live.isEmpty() -> "—"
                live.size == 3 && live.max() - live.min() < 1 -> "3 фазы · ${EnergyText.volts(live.first())}"
                else -> "${live.size} из 3 фаз · ${EnergyText.number(live.min(), 0)}–${EnergyText.volts(live.max())}"
            }
        } else EnergyText.volts(voltage.takeIf { it.shown }?.value)
        val ac: Boolean? = when (status) {
            EnergyState.GridStatus.PRESENT, EnergyState.GridStatus.FAULTY -> true
            EnergyState.GridStatus.ABSENT -> false
            EnergyState.GridStatus.UNKNOWN -> null
        }
        return EnergyState.Grid(status, if (status == EnergyState.GridStatus.FAULTY) level else EnergyState.Level.OK, reason, totalPower, voltage,
            label, frequency, phases, ac, outage, outageText)
    }

    private fun voltageLevel(v: Double?, rules: EnergyConfig.GridRules, margin: Double): EnergyState.Level = when {
        v == null || v < rules.absentBelowV -> EnergyState.Level.OK
        v <= rules.lowCritV + margin || v >= rules.highCritV - margin -> EnergyState.Level.CRIT
        v <= rules.lowWarnV + margin || v >= rules.highWarnV - margin -> EnergyState.Level.WARN
        else -> EnergyState.Level.OK
    }

    // ---- Солнце ----

    private fun pv(config: EnergyConfig, tele: EnergyTelemetry): EnergyState.Pv {
        val channels = (1..config.mpptCount).map { i ->
            val voltage = tele.of(EnergyRoles.pv(i, "voltage"))
            val current = tele.of(EnergyRoles.pv(i, "current"))
            val direct = tele.of(EnergyRoles.pv(i, "power"))
            // Постоянный ток: мощность входа можно взять как U × I, если своего датчика мощности нет.
            val power = if (direct.configured) direct else product(voltage, current)
            EnergyState.Channel(i, power, voltage, current)
        }
        val total = tele.of(EnergyRoles.PV_POWER)
        // Сумма входов (EC-AUD-020): полнота — по числу MPPT топологии, а не по выбранным датчикам; один датчик на двух
        // входах считается один раз; входы без значения делают итог частичным («1 из 2»), а не полным.
        val seen = HashSet<String>()
        val counted = channels.filter { it.power.number != null && (it.power.entityId.isBlank() || seen.add(it.power.entityId)) }
        val sum = if (counted.isEmpty()) null else {
            val watts = counted.sumOf { it.power.number!! }.coerceAtLeast(0.0)
            if (counted.size == config.mpptCount && seen.size + counted.count { it.power.entityId.isBlank() } == counted.size)
                EnergyMeasure(watts, quality = EnergyQuality.VALID, reason = "сумма входов")
            else EnergyMeasure(watts, quality = EnergyQuality.PARTIAL, reason = "${counted.size} из ${config.mpptCount} входов")
        }
        if (total.configured) {
            // Общий датчик главнее суммы; не отвечает — сумма входов вместо него (с пометкой), а не прочерк.
            if (total.live != null || sum == null) return EnergyState.Pv(total, channels, counted.size, config.mpptCount)
            return EnergyState.Pv(sum.copy(quality = if (sum.quality == EnergyQuality.VALID) EnergyQuality.ESTIMATED else sum.quality,
                reason = "общий датчик: ${total.reason.ifBlank { total.quality.title }}; ${sum.reason}"), channels, counted.size, config.mpptCount)
        }
        val withPower = channels.filter { it.power.configured }
        if (withPower.isEmpty()) return EnergyState.Pv(EnergyMeasure.NONE, channels, 0, config.mpptCount)
        return EnergyState.Pv(sum ?: withPower.first().power, channels, counted.size, config.mpptCount)
    }

    private fun product(a: EnergyMeasure, b: EnergyMeasure): EnergyMeasure {
        if (!a.configured || !b.configured) return EnergyMeasure.NONE
        val x = a.live; val y = b.live
        return if (x == null || y == null) EnergyMeasure(quality = EnergyQuality.UNAVAILABLE, reason = "нет напряжения или тока")
            else EnergyMeasure(x * y, quality = EnergyQuality.VALID, reason = "напряжение × ток")
    }

    // ---- Дом ----

    private fun house(config: EnergyConfig, tele: EnergyTelemetry, idle: Double): EnergyState.House {
        val power = tele.of(EnergyRoles.HOUSE_POWER).let { m -> if (m.value != null && m.value < 0 && m.value > -idle) m.copy(value = 0.0) else m }
        val voltage = tele.of(EnergyRoles.HOUSE_VOLTAGE)
        val sensor = tele.of(EnergyRoles.HOUSE_POWERED)
        val powered: Boolean? = when {
            sensor.live != null -> sensor.live != 0.0
            voltage.live != null -> voltage.live!! >= config.grid.absentBelowV
            (power.live ?: 0.0) > idle -> true
            else -> null
        }
        val lightM = tele.of(EnergyRoles.HOUSE_LIGHT)
        val light = when {
            !lightM.configured -> EnergyState.Light.UNSET
            lightM.live == null -> EnergyState.Light.UNKNOWN
            lightM.live != 0.0 -> EnergyState.Light.ON
            else -> EnergyState.Light.OFF
        }
        return EnergyState.House(power, voltage, tele.of(EnergyRoles.HOUSE_FREQUENCY), powered, light, tele.of(EnergyRoles.BYPASS).live == 1.0)
    }

    // ---- АКБ ----

    /**
     * Разброс ячеек, мВ: по списку ячеек каждого блока (нужен [source]), иначе по датчикам «минимум / максимум».
     * Блоки не смешиваются — берётся наибольший разброс.
     */
    fun cellDelta(config: EnergyConfig, source: EnergyInputs?, tele: EnergyTelemetry): Double? {
        val deltas = config.batteries.mapIndexedNotNull { i, battery ->
            val cells = if (source == null) emptyList()
                else battery.cells.mapNotNull { EnergyTelemetry.source(EnergyRoles.Kind.VOLTAGE, EnergyConfig.Source(it), source).live }
            if (cells.size >= 2 && cells.size == battery.cells.size) (cells.max() - cells.min()) * 1_000
            else {
                val lo = tele.of(EnergyRoles.bat(i + 1, "cell_min")).live
                val hi = tele.of(EnergyRoles.bat(i + 1, "cell_max")).live
                // Минимум больше максимума — не «отрицательный разбаланс», а неверные данные (EC-AUD-030).
                if (lo != null && hi != null && hi >= lo) (hi - lo) * 1_000 else null
            }
        }
        return deltas.maxOrNull()
    }

    /**
     * Заряд, который в HA давно не менялся (подтверждение только по last_updated), — не обязательно застывший: от сети
     * без солнца при полной АКБ он стоит хоть днями. Решается не по одному показанию, а по тому, что делала вся система
     * с момента этого значения (EC-REV-001):
     * - энергия АКБ (заряд − разряд нарастающим итогом) ни разу не уходила больше чем на 1 % ёмкости — на столько
     *   меняется показание заряда (шаг 1 %); по записанной истории её мощности ([evidence]); время, которое история не
     *   покрывает (панель была выключена), оценивается по текущей мощности, но не больше [STEADY_SOC_MAX_MS];
     * - сеть за это время не пропадала (иначе дом жил от АКБ и заряд обязан был сдвинуться — датчик завис);
     * - напряжение АКБ стояло (размах больше 5 % — батарея работала);
     * - баланс инвертора не показывал явной работы АКБ: дом не брал заметно больше, чем давали сеть и солнце, и из сети
     *   не приходило заметно больше, чем уходило в дом (так виден и зависший или грубый датчик мощности АКБ).
     * Не подтверждено — значение остаётся «не обновлялось» с объяснением. Метка устройства и heartbeat (STALE) так не обходятся.
     */
    internal const val STEADY_SOC_MAX_MS = 12 * 3_600_000L
    private const val STEADY_OUTAGE_MS = 10 * 60_000L

    internal fun steadySoc(soc: EnergyMeasure, power: EnergyMeasure, capacityKwh: Double, evidence: EnergySocEvidence? = null, wallNow: Long = 0L,
                           gridNow: EnergyState.GridStatus? = null): EnergyMeasure {
        if (soc.quality != EnergyQuality.UNCONFIRMED || soc.value == null || !soc.reason.startsWith("не обновлялось")) return soc
        val age = soc.ageMs ?: return soc
        val watts = power.live ?: return soc
        if (capacityKwh <= 0) return soc
        fun doubt(why: String) = soc.copy(reason = "${soc.reason}: $why")
        fun kwh(v: Double) = EnergyText.number(v, if (v < 1) 2 else 1) + " кВт·ч"
        // История годится, только если она с момента этого значения заряда (допуск — минута записи).
        val history = evidence?.takeIf { abs(it.fromWall - (wallNow - age)) <= 2 * 60_000L }
        if (history != null) {
            if (history.gridAbsentMs >= STEADY_OUTAGE_MS)
                return doubt("за это время сети не было ${EnergyText.lasting(history.gridAbsentMs)} — заряд должен был измениться")
            val lo = history.vMin; val hi = history.vMax
            if (lo != null && hi != null && hi > 0 && (hi - lo) > hi * 0.05)
                return doubt("напряжение АКБ менялось от ${EnergyText.number(lo, 1)} до ${EnergyText.number(hi, 1)} В — батарея работала")
        }
        if (history != null && history.balanceKwh >= capacityKwh * 0.01)
            return doubt("по сети и дому через АКБ прошло около ${kwh(history.balanceKwh)} — заряд должен был измениться")
        val uncovered = (age - (history?.coveredMs ?: 0L)).coerceAtLeast(0L)
        if (uncovered > STEADY_SOC_MAX_MS) return doubt("нет истории мощности АКБ за ${EnergyText.lasting(uncovered)}")
        val movedKwh = (history?.kwh ?: 0.0) + abs(watts) * uncovered / 3_600_000.0 / 1_000.0
        if (movedKwh >= capacityKwh * 0.01) return doubt("энергия АКБ сдвинулась на ${kwh(movedKwh)} — заряд должен был измениться")
        val how = when (gridNow) {
            EnergyState.GridStatus.PRESENT, EnergyState.GridStatus.FAULTY -> "дом от сети, "
            else -> ""
        }
        val through = if (history != null) "${how}энергия АКБ сдвигалась не больше чем на ${kwh(movedKwh)}" else "${how}так и должно быть при этой мощности"
        return soc.copy(quality = EnergyQuality.VALID, reason = "не менялся ${EnergyText.lasting(age)} — $through")
    }

    private fun battery(config: EnergyConfig, tele: EnergyTelemetry, memory: EnergyMemory, now: Long, wallNow: Long, idle: Double,
                        gridNow: EnergyState.GridStatus?): EnergyState.Bat {
        val blocks = config.batteries.mapIndexed { i, b ->
            val n = i + 1
            val voltage = tele.of(EnergyRoles.bat(n, "voltage"))
            val current = tele.of(EnergyRoles.bat(n, "current"))
            val direct = tele.of(EnergyRoles.bat(n, "power"))
            val power = if (direct.configured) direct else product(voltage, current)
            EnergyState.Block(n, b.name, steadySoc(tele.of(EnergyRoles.bat(n, "soc")), power, b.capacityKwh, memory.socEvidence[n], wallNow, gridNow), power,
                voltage, current, tele.of(EnergyRoles.bat(n, "temperature")), b.capacityKwh)
        }
        val single = blocks.size == 1
        // Одна АКБ или общая шина: показания первого блока — общие. Несколько независимых блоков: мощность — сумма,
        // заряд — взвешенный по ёмкости и только когда известны заряд и ёмкость каждого блока.
        val power = if (single) blocks[0].power else {
            val configured = blocks.filter { it.power.configured }
            val live = configured.mapNotNull { it.power.number }
            when {
                configured.isEmpty() -> EnergyMeasure.NONE
                live.isEmpty() -> configured.first().power
                live.size == configured.size && configured.size == blocks.size -> EnergyMeasure(live.sum(), quality = EnergyQuality.VALID, reason = "сумма блоков")
                else -> EnergyMeasure(live.sum(), quality = EnergyQuality.PARTIAL, reason = "${live.size} из ${blocks.size} блоков")
            }
        }
        val soc = if (single) blocks[0].soc else {
            val pairs = blocks.map { it.soc.live to it.capacityKwh }
            when {
                blocks.none { it.soc.configured } -> EnergyMeasure.NONE
                pairs.all { it.first != null && it.second > 0 } ->
                    EnergyMeasure(EnergyMath.weightedSoc(pairs.map { it.first!! to it.second }), quality = EnergyQuality.VALID, reason = "по ёмкости блоков")
                else -> EnergyMeasure(quality = EnergyQuality.UNAVAILABLE,
                    reason = "заряд известен у ${pairs.count { it.first != null }} из ${blocks.size} блоков" +
                        if (pairs.any { it.second <= 0 }) "; не у всех задана ёмкость" else "")
            }
        }
        val watts = power.number
        val direction = when {
            watts == null -> EnergyState.Direction.UNKNOWN
            abs(watts) <= idle -> EnergyState.Direction.IDLE
            watts > 0 -> EnergyState.Direction.CHARGE
            else -> EnergyState.Direction.DISCHARGE
        }
        // Время до цели или резерва — только по полной мощности АКБ: часть блоков (PARTIAL) или неподтверждённое — без ETA (EC-AUD-025).
        val full = power.live
        val average = memory.batteryAverage.update(full?.takeIf { abs(it) > idle }, now) ?: full
        val estimate = memory.estimator?.invoke(soc.live, average, idle)
            ?: EnergyMath.estimate(config.capacityKwh, soc.live, config.battery, average, idle)
        val chemistry = config.batteries.firstOrNull()?.chemistry.orEmpty()
        val label = config.display.batteryLabel.ifBlank { if (chemistry.isBlank()) "АКБ" else "АКБ · $chemistry" }
        return EnergyState.Bat(soc, power, blocks[0].voltage, direction, estimate, config.battery.reservePct, config.battery.targetPct, label, blocks)
    }

    // ---- Инвертор ----

    private fun inverter(config: EnergyConfig, tele: EnergyTelemetry, house: EnergyState.House): EnergyState.Inv {
        val modeRaw = tele.of(EnergyRoles.INV_MODE).takeIf { it.quality == EnergyQuality.VALID }?.text
        val online = tele.of(EnergyRoles.INV_ONLINE).live?.let { it != 0.0 }
        fun flag(role: String) = tele.of(role).takeIf { it.quality == EnergyQuality.VALID }?.text?.takeIf(InverterModel::isActiveFlag)
            ?.let { raw -> raw.trim().takeIf { it.lowercase() !in setOf("on", "true", "yes", "да") && it.toDoubleOrNull() == null } ?: raw.trim().toDoubleOrNull()?.let { "код ${it.toInt()}" } ?: "" }
        val bmsFault = (1..config.batteries.size).firstNotNullOfOrNull { flag(EnergyRoles.bat(it, "fault"))?.let { text -> "BMS" + if (text.isBlank()) "" else ": $text" } }
        val fault = flag(EnergyRoles.INV_FAULT) ?: bmsFault
        val faultRoles = listOf(EnergyRoles.INV_FAULT) + (1..config.batteries.size).map { EnergyRoles.bat(it, "fault") }
        val faultUnknown = fault == null && faultRoles.any { tele.of(it).configured && tele.of(it).quality != EnergyQuality.VALID }
        val load = tele.of(EnergyRoles.INV_LOAD).live
            ?: house.power.live?.takeIf { config.ratedPowerW > 0 }?.let { abs(it) * 100 / config.ratedPowerW }
        val mode = when {
            online == false -> "нет связи"
            fault != null -> "авария"
            modeRaw != null -> modeLabel(modeRaw)
            else -> ""
        }
        return EnergyState.Inv(config.inverterName, config.inverterModel, modeRaw, mode, online, fault, flag(EnergyRoles.INV_WARNING), load,
            tele.of(EnergyRoles.INV_TEMPERATURE), faultUnknown, faultRoles.any { tele.of(it).configured })
    }

    /** Подпись режима по тексту датчика. Числовые коды у каждого инвертора свои — показываются как есть. */
    fun modeLabel(raw: String): String {
        val text = raw.trim()
        if (text.toDoubleOrNull() != null) return "режим $text"
        return when (InverterModel.parseMode(text)) {
            InverterModel.Mode.GRID -> "от сети"
            InverterModel.Mode.OFF_GRID -> "автономно"
            InverterModel.Mode.BYPASS -> "байпас"
            InverterModel.Mode.CHARGING -> "заряд"
            InverterModel.Mode.STANDBY -> "ожидание"
            InverterModel.Mode.FAULT -> "авария"
            InverterModel.Mode.UNKNOWN -> text.take(18)
        }
    }

    // ---- Небо ----

    private fun sky(tele: EnergyTelemetry): EnergyState.Sky {
        val sun = tele.of(EnergyRoles.SUN)
        val weather = tele.of(EnergyRoles.WEATHER).takeIf { it.quality == EnergyQuality.VALID }?.text?.lowercase()
        val daylight = when {
            sun.quality != EnergyQuality.VALID -> if (weather == "clear-night") EnergyState.Daylight.NIGHT else if (weather == "sunny") EnergyState.Daylight.DAY else EnergyState.Daylight.UNKNOWN
            else -> when (sun.text?.lowercase()) {
                "above_horizon", "day", "день" -> EnergyState.Daylight.DAY
                "below_horizon", "night", "ночь" -> EnergyState.Daylight.NIGHT
                "dawn", "рассвет" -> EnergyState.Daylight.DAWN
                "dusk", "сумерки" -> EnergyState.Daylight.DUSK
                else -> EnergyState.Daylight.UNKNOWN
            }
        }
        val kind = when (weather) {
            null -> EnergyState.Weather.UNKNOWN
            "sunny", "clear-night", "clear" -> EnergyState.Weather.CLEAR
            "partlycloudy" -> EnergyState.Weather.PARTLY
            "cloudy", "windy", "windy-variant" -> EnergyState.Weather.CLOUDY
            "rainy", "pouring", "hail" -> EnergyState.Weather.RAIN
            "snowy", "snowy-rainy" -> EnergyState.Weather.SNOW
            "lightning", "lightning-rainy" -> EnergyState.Weather.STORM
            "fog" -> EnergyState.Weather.FOG
            else -> EnergyState.Weather.UNKNOWN
        }
        return EnergyState.Sky(daylight, kind, weather != null || sun.quality == EnergyQuality.VALID)
    }

    /** Высота солнца из атрибутов `sun.sun` уточняет рассвет и сумерки: между −6° и +6°. */
    fun twilight(elevation: Double?, rising: Boolean?): EnergyState.Daylight? = when {
        elevation == null || elevation !in -6.0..6.0 -> null
        rising == true -> EnergyState.Daylight.DAWN
        rising == false -> EnergyState.Daylight.DUSK
        else -> null
    }

    // ---- Простая фраза ----

    /** Одна понятная фраза: что сейчас происходит с электричеством в доме. */
    fun hint(link: EnergyState.Link, grid: EnergyState.Grid, house: EnergyState.House, battery: EnergyState.Bat, inverter: EnergyState.Inv,
             flows: EnergyState.Flows): String {
        link.title?.let { return it }
        if (inverter.fault != null) return "Авария" + if (inverter.fault.isBlank()) "" else ": ${inverter.fault}"
        if (house.powered == false) return "Дом без электричества"
        if (house.bypass) return "Дом питается от сети в обход инвертора"
        val sources = buildList {
            if (flows.pv.active) add("солнца")
            if (flows.battery.active && flows.battery.inward) add("батареи")
            if (flows.grid.active && flows.grid.inward) add("сети")
        }
        val charging = flows.battery.active && !flows.battery.inward
        val from = when (sources.size) {
            0 -> if (house.power.live != null && !flows.house.active) "Дом почти ничего не тратит" else ""
            1 -> "Дом питается от ${sources[0]}"
            2 -> "Дом питается от ${sources[0]} и ${sources[1]}"
            else -> "Дом питается от ${sources[0]}, ${sources[1]} и ${sources[2]}"
        }
        if (grid.status == EnergyState.GridStatus.ABSENT) {
            val eta = battery.estimate.etaSeconds?.takeIf { battery.direction == EnergyState.Direction.DISCHARGE }
            return (if (sources.isEmpty()) "Сети нет" else from.replace("Дом питается", "Работаем")) +
                (eta?.let { " · до резерва ${EnergyText.about(it)}" } ?: "")
        }
        if (grid.status == EnergyState.GridStatus.UNKNOWN && from.isEmpty()) return "Нет данных о сети: ${grid.reason}"
        return when {
            from.isEmpty() -> if (charging) "Батарея заряжается" else ""
            charging -> "$from · батарея заряжается"
            else -> from
        }
    }
}

/** Оценка энергии АКБ для плитки. Всё, что неизвестно, — null; «0» означает измеренный ноль. */
internal data class EnergyBatteryEstimate(
    /** Расчётный остаток до 0 %, кВт·ч — не обещание доступной энергии. */
    val remainingKwh: Double? = null,
    /** Энергия до заданного резерва, кВт·ч. */
    val toReserveKwh: Double? = null,
    val toTargetKwh: Double? = null,
    /** Секунд до цели (заряд) или до резерва (разряд); null — не считается. */
    val etaSeconds: Double? = null,
    /** «До 100% ≈ 3 ч», «До резерва ≈ 4 ч 30 мин», «Ожидание», «Цель достигнута», «—». */
    val etaText: String = "—",
    val method: String = "",
    /** Уверенность: 0 — низкая, 1 — средняя, 2 — высокая. Это не вероятность. */
    val confidence: Int = 0,
    /** Ёмкость, по которой считалось, кВт·ч. */
    val capacityKwh: Double? = null
)

/** Формулы «Энергоцентра» (docs/energy-center.md, «Расчёты»). Чистые функции; единицы — в названиях. */
internal object EnergyMath {
    /** Остаток баланса, Вт: PV + сеть (импорт +) − АКБ (заряд +) − дом. */
    fun balance(pvW: Double, gridW: Double, batteryW: Double, houseW: Double) = pvW + gridW - batteryW - houseW

    /** Заряд нескольких АКБ, взвешенный по ёмкости: Σ(C·S) / ΣC. */
    fun weightedSoc(blocks: List<Pair<Double, Double>>): Double {
        val capacity = blocks.sumOf { it.second }
        return if (capacity <= 0) Double.NaN else blocks.sumOf { it.first * it.second } / capacity
    }

    fun remainingKwh(capacityKwh: Double, socPct: Double) = capacityKwh * socPct / 100.0
    fun toReserveKwh(capacityKwh: Double, socPct: Double, reservePct: Double) = (capacityKwh * (socPct - reservePct) / 100.0).coerceAtLeast(0.0)
    fun toTargetKwh(capacityKwh: Double, socPct: Double, targetPct: Double) = (capacityKwh * (targetPct - socPct) / 100.0).coerceAtLeast(0.0)

    /** Время заряда до цели, ч: энергия / (η · мощность). */
    fun chargeHours(toTargetKwh: Double, powerW: Double, eta: Double) = toTargetKwh / (eta * powerW / 1_000.0)
    /** Время разряда до резерва, ч: энергия · η / мощность. */
    fun dischargeHours(toReserveKwh: Double, powerW: Double, eta: Double) = toReserveKwh * eta / (powerW / 1_000.0)

    /** Режим A: заряд × ёмкость. [capacityKwh] ≤ 0 — ёмкость неизвестна: остаётся только заряд в процентах. */
    fun estimate(capacityKwh: Double, socPct: Double?, rules: EnergyConfig.BatteryRules, averageW: Double?, idleW: Double,
                 method: String = "по заряду и паспортной ёмкости", confidence: Int = 0): EnergyBatteryEstimate {
        if (socPct == null || socPct < 0 || socPct > 100) return EnergyBatteryEstimate(method = "нет заряда")
        val target = rules.targetPct
        val reached = when {
            averageW == null -> null
            abs(averageW) <= idleW -> "Ожидание"
            averageW > 0 && socPct >= target - 0.05 -> "Цель достигнута"
            averageW < 0 && socPct <= rules.reservePct + 0.05 -> "Резерв достигнут"
            else -> null
        }
        if (capacityKwh <= 0) return EnergyBatteryEstimate(etaText = reached ?: "—", method = "ёмкость не задана")
        val remaining = remainingKwh(capacityKwh, socPct)
        val reserve = toReserveKwh(capacityKwh, socPct, rules.reservePct)
        val toTarget = toTargetKwh(capacityKwh, socPct, target)
        var seconds: Double? = null
        val text = reached ?: when {
            averageW == null -> "—"
            averageW > 0 -> {
                seconds = chargeHours(toTarget, averageW, rules.etaCharge) * 3_600
                "До ${EnergyText.number(target, 0)}% ${EnergyText.about(seconds)}"
            }
            else -> {
                seconds = dischargeHours(reserve, -averageW, rules.etaDischarge) * 3_600
                "До резерва ${EnergyText.about(seconds)}"
            }
        }
        return EnergyBatteryEstimate(remaining, reserve, toTarget, seconds?.takeIf { it.isFinite() && it >= 0 }, text, method, confidence, capacityKwh)
    }
}
