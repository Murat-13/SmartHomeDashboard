package com.example.smarthomedashboard

import com.example.smarthomedashboard.data.TileEntity
import org.json.JSONObject

/**
 * Несохранённый черновик плитки «Энергоцентр». Ничего не пишет: плитка меняется только через [applyTo] и явное
 * «Сохранить» редактора. Отмена отбрасывает черновик целиком; живая плитка до сохранения не меняется.
 */
internal class EnergyDraft(val original: TileEntity, initial: EnergyConfig? = null, title: String? = null) {
    private val originalConfig = EnergyConfig.from(original.config)
    var config: EnergyConfig = initial ?: originalConfig
        private set
    var title: String = title ?: original.title
        private set

    val isDirty get() = config != originalConfig || title != original.title

    fun setTitle(value: String) { title = value }
    fun update(change: (EnergyConfig) -> EnergyConfig) { config = change(config) }

    /** Ошибка, из-за которой сохранять нельзя; null — всё в порядке. */
    fun validationError(): String? {
        if (config.readOnly) return "Плитка настроена более новой версией приложения. Обновите приложение, чтобы менять её настройки."
        if (title.isBlank()) return "Введите название плитки"
        if (config.systemId.isBlank()) return "Имя энергосистемы не может быть пустым"
        val b = config.battery
        if (b.reservePct !in 0.0..100.0 || b.targetPct !in 0.0..100.0) return "Резерв и цель заряда — от 0 до 100%"
        if (b.reservePct > b.targetPct) return "Резерв не может быть больше цели заряда"
        if (b.etaCharge <= 0 || b.etaCharge > 1 || b.etaDischarge <= 0 || b.etaDischarge > 1) return "КПД заряда и разряда — больше 0 и не больше 100%"
        // Пределы те же, что при чтении настроек: значение за ними при следующей загрузке молча стало бы значением по умолчанию.
        if (config.ratedPowerW !in 0.0..10_000_000.0) return "Номинальная мощность инвертора — от 0 до 10 000 000 Вт"
        if (b.idleW !in 0.0..10_000.0) return "Порог «ожидания» АКБ — от 0 до 10 000 Вт"
        if (b.maxChargeW !in 0.0..10_000_000.0 || b.maxDischargeW !in 0.0..10_000_000.0) return "Пределы мощности АКБ — от 0 до 10 000 000 Вт"
        if (b.etaInverter <= 0 || b.etaInverter > 1) return "КПД инвертора — больше 0 и не больше 100%"
        val g = config.grid
        if (g.nominalV !in 1.0..100_000.0) return "Номинальное напряжение сети — от 1 до 100 000 В"
        if (g.absentBelowV > 100_000.0) return "Порог «сети нет» — не больше 100 000 В"
        if (!(g.absentBelowV < g.lowCritV && g.lowCritV < g.lowWarnV && g.lowWarnV < g.highWarnV && g.highWarnV < g.highCritV))
            return "Пороги напряжения сети должны идти по возрастанию: «нет сети» < авария < предупреждение < предупреждение < авария"
        if (g.warnHz >= g.critHz) return "Порог предупреждения по частоте должен быть меньше порога аварии"
        if (config.batteries.any { it.name.isBlank() }) return "У каждой АКБ должно быть название"
        duplicateSource()?.let { return it }
        config.controls.firstOrNull { it.entityId.isNotBlank() && it.domain !in EnergyControlConfig.DOMAINS }?.let {
            return "«${it.label}»: сущностью ${it.entityId} панель управлять не умеет (нужны select, number, switch, input_*, script или automation)"
        }
        config.rules.firstOrNull { it.executor == EnergyRuleConfig.Executor.LOCAL && it.controlId.isNotBlank() && config.controls.none { c -> c.id == it.controlId } }?.let {
            return "Правило «${it.name}» ссылается на удалённую функцию управления"
        }
        config.rules.firstOrNull { it.executor == EnergyRuleConfig.Executor.HA && it.haAutomation.isNotBlank() && !it.haAutomation.startsWith("automation.") }?.let {
            return "Правило «${it.name}»: исполнитель «сервер» — только сущность automation.*"
        }
        return null
    }

    /**
     * Один и тот же датчик в слагаемых одной суммы (входы солнца, блоки АКБ, фазы) или одновременно как итог и как
     * слагаемое — мощность посчиталась бы дважды.
     */
    private fun duplicateSource(): String? {
        val defs = config.catalog().associateBy { it.id }
        fun primary(role: String) = config.role(role).sources.firstOrNull()?.takeIf { it.entityId.isNotBlank() }?.let { it.entityId to it.attribute }
        val groups = listOf(
            (1..config.mpptCount).map { EnergyRoles.pv(it, "power") } + EnergyRoles.PV_POWER,
            (1..config.batteries.size).map { EnergyRoles.bat(it, "power") },
            (1..config.batteries.size).map { EnergyRoles.bat(it, "soc") },
            if (config.gridPhases == 3) (1..3).map { EnergyRoles.phasePower(it) } + EnergyRoles.GRID_POWER else emptyList()
        )
        groups.forEach { roles ->
            val seen = HashMap<Pair<String, String>, String>()
            roles.forEach { role ->
                val source = primary(role) ?: return@forEach
                val other = seen.put(source, role)
                if (other != null) return "Датчик ${source.first} выбран дважды: «${defs[other]?.label ?: other}» и «${defs[role]?.label ?: role}». Мощность посчиталась бы два раза."
            }
        }
        return null
    }

    fun applyTo(tile: TileEntity): TileEntity = tile.copy(title = title.trim(), config = config.writeTo(tile.config))

    fun saveState(): String = JSONObject()
        .put("original", JSONObject().put("id", original.id).put("config", original.config).put("title", original.title))
        .put("title", title)
        .put("config", config.toJson())
        // Без правок черновик после поворота — снова исходная плитка: перевод в JSON и обратно нормализует значения и
        // теряет пометку «настроена более новой версией», и выход спросил бы о несуществующих изменениях.
        .put("changed", config != originalConfig)
        .toString()

    companion object {
        /** Восстанавливает черновик той же неизменённой плитки (поворот экрана); иначе null. */
        fun restore(state: String, original: TileEntity): EnergyDraft? {
            val json = JSONObject(state)
            val saved = json.getJSONObject("original")
            if (saved.optString("id") != original.id || saved.optString("config") != original.config ||
                saved.optString("title") != original.title) return null
            val title = json.optString("title")
            val draft = EnergyDraft(original, title = title)
            // Плитка более новой версии только читается: черновик не подменяется версией этой сборки (иначе после поворота
            // запрет сохранения пропал бы и «Сохранить» переписало бы новый формат старым).
            if (draft.originalConfig.readOnly || !json.optBoolean("changed", true)) return draft
            return EnergyDraft(original, EnergyConfig.fromJson(json.getJSONObject("config")), title)
        }
    }
}

/**
 * Перенос уже выбранных владельцем датчиков из плиток «Инвертор», «АКБ Modern» и «Электропитание Modern» в роли
 * «Энергоцентра». Это не подбор по названию: берутся только привязки, которые владелец сам сделал в тех плитках, и
 * только в роли, где источник ещё не выбран. Старые плитки при этом не меняются.
 */
internal object EnergyImport {
    data class Result(val config: EnergyConfig, val taken: Int)

    fun from(tiles: List<TileEntity>, into: EnergyConfig): Result {
        var config = into
        var taken = 0
        fun take(role: String, row: BatteryModernConfig.Row?, invert: Boolean = false) {
            val entity = row?.entityId?.trim().orEmpty()
            if (entity.isEmpty() || config.role(role).sources.any { it.entityId.isNotBlank() }) return
            if (config.catalog().none { it.id == role }) return
            config = config.withRole(config.role(role).copy(sources = listOf(EnergyConfig.Source(entity, unit = row?.unit.orEmpty(), invert = invert))))
            taken++
        }
        tiles.filter { it.type == InverterModernConfig.TYPE }.forEach { tile ->
            val c = InverterModernConfig.from(tile.config)
            take(EnergyRoles.PV_POWER, c.row(InverterModernConfig.ROLE_PV_POWER))
            take(EnergyRoles.pv(1, "power"), c.row(InverterModernConfig.ROLE_PV1_POWER))
            take(EnergyRoles.pv(1, "voltage"), c.row(InverterModernConfig.ROLE_PV1_VOLTAGE))
            take(EnergyRoles.pv(2, "power"), c.row(InverterModernConfig.ROLE_PV2_POWER))
            take(EnergyRoles.pv(2, "voltage"), c.row(InverterModernConfig.ROLE_PV2_VOLTAGE))
            take(EnergyRoles.BAT_POWER, c.row(InverterModernConfig.ROLE_BATTERY_POWER), c.invertBatterySign)
            take(EnergyRoles.BAT_VOLTAGE, c.row(InverterModernConfig.ROLE_BATTERY_VOLTAGE))
            take(EnergyRoles.BAT_CURRENT, c.row(InverterModernConfig.ROLE_BATTERY_CURRENT), c.invertBatterySign)
            take(EnergyRoles.BAT_SOC, c.row(InverterModernConfig.ROLE_BATTERY_SOC))
            take(EnergyRoles.GRID_POWER, c.row(InverterModernConfig.ROLE_GRID_POWER), c.invertGridSign)
            take(EnergyRoles.GRID_VOLTAGE, c.row(InverterModernConfig.ROLE_GRID_VOLTAGE))
            take(EnergyRoles.GRID_FREQUENCY, c.row(InverterModernConfig.ROLE_GRID_FREQUENCY))
            take(EnergyRoles.HOUSE_POWER, c.row(InverterModernConfig.ROLE_LOAD_POWER))
            take(EnergyRoles.HOUSE_VOLTAGE, c.row(InverterModernConfig.ROLE_LOAD_VOLTAGE))
            take(EnergyRoles.HOUSE_CURRENT, c.row(InverterModernConfig.ROLE_LOAD_CURRENT))
            take(EnergyRoles.HOUSE_APPARENT, c.row(InverterModernConfig.ROLE_LOAD_APPARENT))
            take(EnergyRoles.INV_LOAD, c.row(InverterModernConfig.ROLE_LOAD_PERCENT))
            take(EnergyRoles.INV_MODE, c.row(InverterModernConfig.ROLE_MODE))
            take(EnergyRoles.INV_FAULT, c.row(InverterModernConfig.ROLE_FAULT))
            take(EnergyRoles.INV_WARNING, c.row(InverterModernConfig.ROLE_WARNING))
            if (config.ratedPowerW <= 0) config = config.copy(ratedPowerW = c.ratedPowerW)
            // Приоритет источника: та же сущность `select` становится функцией управления — под PIN, как в «Инверторе».
            val priority = c.row(InverterModernConfig.ROLE_PRIORITY)?.entityId?.trim().orEmpty()
            if (priority.isNotEmpty() && config.controls.none { it.entityId == priority }) {
                config = config.copy(controls = config.controls + EnergyControlConfig("priority", EnergyControlConfig.Kind.PRIORITY,
                    "Приоритет питания", priority, policy = EnergyPolicy.PIN,
                    optionLabels = listOf("SBU", "SUB", "UTI", "USB", "SOL", "SUF").associateWith(InverterModel::priorityLabel)))
                taken++
            }
        }
        tiles.filter { it.type == BatteryModernConfig.TYPE }.forEach { tile ->
            val c = BatteryModernConfig.from(tile.config)
            take(EnergyRoles.BAT_SOC, c.row(BatteryModernConfig.ROLE_SOC))
            take(EnergyRoles.BAT_POWER, c.row(BatteryModernConfig.ROLE_POWER), c.invertPowerSign)
            take(EnergyRoles.BAT_VOLTAGE, c.row(BatteryModernConfig.ROLE_VOLTAGE))
            take(EnergyRoles.BAT_CURRENT, c.row("current"), c.invertPowerSign)
            take(EnergyRoles.BAT_TEMPERATURE, c.row(BatteryModernConfig.ROLE_TEMPERATURE))
            take(EnergyRoles.BAT_SOH, c.row("health"))
            take(EnergyRoles.BAT_CYCLES, c.row("cycles"))
            take(EnergyRoles.BAT_CELL_MAX, c.row("highest_cell_voltage"))
            take(EnergyRoles.BAT_CELL_MIN, c.row("lowest_cell_voltage"))
            take(EnergyRoles.bat(1, "fault"), c.row("problem"))
        }
        tiles.filter { it.type == PowerModernConfig.TYPE }.forEach { tile ->
            val c = PowerModernConfig.from(tile.config)
            fun row(role: String) = c.rows.firstOrNull { it.role == role }
            if (c.profile == PowerModernConfig.PROFILE_INVERTER) {
                take(EnergyRoles.HOUSE_VOLTAGE, row(PowerModernConfig.ROLE_VOLTAGE))
                take(EnergyRoles.HOUSE_POWER, row(PowerModernConfig.ROLE_POWER))
                take(EnergyRoles.HOUSE_FREQUENCY, row(PowerModernConfig.ROLE_FREQUENCY))
            } else {
                take(EnergyRoles.GRID_VOLTAGE, row(PowerModernConfig.ROLE_VOLTAGE))
                take(EnergyRoles.GRID_POWER, row(PowerModernConfig.ROLE_POWER))
                take(EnergyRoles.GRID_FREQUENCY, row(PowerModernConfig.ROLE_FREQUENCY))
            }
        }
        // Погода — из плитки погоды или «Часы · Погода · Климат», если там выбрана сущность HA.
        if (config.role(EnergyRoles.WEATHER).sources.isEmpty()) {
            val weather = tiles.firstNotNullOfOrNull { tile ->
                when (tile.type) {
                    "weather" -> WeatherEntityResolver.resolve(tile.config)
                    HomeClimateConfig.TYPE -> HomeClimateConfig.from(tile.config).weather.entityId
                    else -> null
                }?.takeIf { it.startsWith("weather.") }
            }
            if (weather != null) { config = config.withRole(EnergyConfig.Role(EnergyRoles.WEATHER, listOf(EnergyConfig.Source(weather)))); taken++ }
        }
        return Result(config, taken)
    }
}
