package com.example.smarthomedashboard

import java.math.BigDecimal

/**
 * Текст автоматизации Home Assistant из правила «Энергоцентра» (EC-AUD-007, 013). Компилятор отказывает, если не может
 * доказать, что HA выполнит то же самое: резервные источники, атрибуты, обратный знак у чисел, свой контроль свежести,
 * сумма входов или нескольких АКБ, неизвестная единица — отказ с причиной, а не «примерно похожий» текст.
 *
 * Что делается всегда: все условия — через И (и как триггеры, и как условия), дни недели и окно через полночь — точно
 * (день — по началу окна), пороги — без округления и в единицах сущности, строки экранированы, автоматизация создаётся
 * выключенной (`initial_state: false`). Выдача текста в интерфейсе закрыта блокировкой A — компилятор проверяется тестами.
 */
internal object EnergyYaml {
    data class Result(val text: String?, val refusal: String?)

    private val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

    /** [unitOf] — единица сущности в HA (`unit_of_measurement`); null — неизвестна. */
    fun compile(rule: EnergyRuleConfig, config: EnergyConfig, unitOf: (String) -> String?): Result {
        fun refuse(why: String) = Result(null, why)
        rule.problem(config)?.let { return refuse(it) }
        val control = config.controls.firstOrNull { it.id == rule.controlId } ?: return refuse("не выбрана функция управления")
        // Те же запреты, что и у команды с панели (EnergyCommands.blocked): текст автоматизации их не обходит.
        if (!ENTITY.matches(control.entityId)) return refuse("имя сущности «${control.entityId}» — не сущность Home Assistant")
        if (control.policy == EnergyPolicy.FORBIDDEN) return refuse("эта команда запрещена в настройках плитки")
        if (config.controls.any { it.id != control.id && it.policy == EnergyPolicy.FORBIDDEN && (it.entityId == control.entityId || it.readback == control.readback) })
            return refuse("эта сущность запрещена в другой функции плитки")
        val cap = EnergyCapabilities.of(control.kind) ?: return refuse("своя функция закрыта: её действие не проверить")
        if (control.domain !in cap.domains) return refuse("для «${control.kind.title}» нужна сущность ${cap.domains.joinToString(" / ")}")
        if (EnergyCapabilities.bms(config, control.entityId, null)) return refuse("записи в BMS запрещены")
        val triggers = StringBuilder()
        val conditions = StringBuilder()

        // Окно и дни.
        if (rule.fromMinute != rule.toMinute) triggers.append("    - trigger: time\n      at: \"").append(EnergyAutomation.clock(rule.fromMinute)).append(":00\"\n")
        val days = (0..6).filter { rule.days == 0 || rule.days and (1 shl it) != 0 }
        fun days(list: List<Int>) = list.joinToString(", ", "[", "]") { WEEKDAYS[it] }
        when {
            rule.fromMinute == rule.toMinute -> if (rule.days != 0) conditions.append("    - condition: time\n      weekday: ").append(days(days)).append('\n')
            rule.fromMinute < rule.toMinute -> {
                conditions.append("    - condition: time\n      after: \"").append(EnergyAutomation.clock(rule.fromMinute)).append(":00\"\n      before: \"")
                    .append(EnergyAutomation.clock(rule.toMinute)).append(":00\"\n")
                if (rule.days != 0) conditions.append("      weekday: ").append(days(days)).append('\n')
            }
            else -> {
                // Через полночь: до полуночи — день начала окна, после — следующий (день правила — по началу окна).
                conditions.append("    - condition: or\n      conditions:\n")
                conditions.append("        - condition: time\n          after: \"").append(EnergyAutomation.clock(rule.fromMinute)).append(":00\"\n")
                if (rule.days != 0) conditions.append("          weekday: ").append(days(days)).append('\n')
                conditions.append("        - condition: time\n          before: \"").append(EnergyAutomation.clock(rule.toMinute)).append(":00\"\n")
                if (rule.days != 0) conditions.append("          weekday: ").append(days(days.map { (it + 1) % 7 })).append('\n')
            }
        }

        // Условия: одна сущность на роль, без атрибутов и резервов; порог — в единице сущности, точно.
        for (c in rule.conditions) {
            val roleId = when (c.what) {
                EnergyRuleConfig.SOC -> EnergyRoles.BAT_SOC
                EnergyRuleConfig.PV -> EnergyRoles.PV_POWER
                EnergyRuleConfig.HOUSE -> EnergyRoles.HOUSE_POWER
                EnergyRuleConfig.GRID -> EnergyRoles.GRID_PRESENT
                else -> return refuse("незнакомое условие «${c.what}»")
            }
            if (c.what == EnergyRuleConfig.SOC && config.batteries.size > 1) return refuse("заряд нескольких АКБ панель считает сама — в HA нужен готовый датчик")
            val role = config.role(roleId)
            val sources = role.sources.filter { it.entityId.isNotBlank() }
            if (sources.isEmpty()) return refuse(if (c.what == EnergyRuleConfig.PV) "солнце считается суммой входов — в HA нужен готовый датчик" else "у условия «${EnergyRuleConfig.SUBJECTS[c.what]}» нет датчика")
            if (sources.size > 1) return refuse("резервные источники «${EnergyRuleConfig.SUBJECTS[c.what]}» в HA не повторить")
            if (role.fresh.custom) return refuse("свой контроль свежести «${EnergyRuleConfig.SUBJECTS[c.what]}» в HA не повторить")
            val source = sources.single()
            if (source.attribute.isNotBlank()) return refuse("значение берётся из атрибута ${source.attribute} — нужен датчик с этим значением")
            val entity = source.entityId.trim()
            if (!ENTITY.matches(entity)) return refuse("имя датчика «$entity» — не сущность Home Assistant")
            if (c.what == EnergyRuleConfig.GRID) {
                if (entity.substringBefore('.') !in setOf("binary_sensor", "input_boolean", "switch")) return refuse("датчик сети $entity — не «вкл/выкл»")
                // Панель решает «сеть есть» ещё и по напряжению и частоте (вне нормы — «неисправна», не «есть»): одним
                // состоянием датчика это не повторить (EC-REV-006).
                val qualityRoles = (1..config.gridPhases).map { EnergyRoles.phase(EnergyRoles.GRID_VOLTAGE, it) } + EnergyRoles.GRID_FREQUENCY
                if (qualityRoles.any { config.role(it).configured }) return refuse("сеть панель оценивает и по напряжению — в HA нужен готовый датчик «сеть в норме»")
                // «Сеть есть» (значение 1) выше порога или «нет» (0) ниже — в состояние датчика с учётом «наоборот».
                val always = if (c.below) c.value > 1.0 else c.value < 0.0
                val never = if (c.below) c.value <= 0.0 else c.value >= 1.0
                if (always) return refuse("условие сети выполняется всегда")
                if (never) return refuse("условие сети не выполняется никогда")
                val wantPresent = !c.below
                val to = if (wantPresent != source.invert) "on" else "off"
                // Возврат сети панель признаёт после выдержки — так же и в HA.
                val hold = if (wantPresent && config.grid.returnConfirmSec > 0) "      for:\n        seconds: ${config.grid.returnConfirmSec}\n" else ""
                triggers.append("    - trigger: state\n      entity_id: ").append(entity).append("\n      to: \"").append(to).append("\"\n").append(hold)
                conditions.append("    - condition: state\n      entity_id: ").append(entity).append("\n      state: \"").append(to).append("\"\n").append(hold)
                continue
            }
            if (source.invert) return refuse("у датчика ${entity} обратный знак — нужен датчик без него")
            val kind = if (c.what == EnergyRuleConfig.SOC) EnergyRoles.Kind.PERCENT else EnergyRoles.Kind.POWER
            val unit = source.unit.ifBlank { unitOf(entity).orEmpty() }
            val factor = EnergyUnits.factor(kind, unit) ?: return refuse("единица «$unit» датчика $entity неизвестна")
            if (unit.isBlank()) return refuse("Home Assistant не сообщил единицу датчика $entity")
            if (source.unit.isNotBlank() && source.unit != unitOf(entity)) return refuse("единица датчика $entity задана в панели вручную")
            // Порог в единицах сущности: 700,4 Вт при датчике в кВт — 0,7004.
            val threshold = BigDecimal.valueOf(c.value).divide(BigDecimal.valueOf(factor)).stripTrailingZeros().toPlainString()
            val side = if (c.below) "below" else "above"
            triggers.append("    - trigger: numeric_state\n      entity_id: ").append(entity).append("\n      ").append(side).append(": ").append(threshold).append('\n')
            conditions.append("    - condition: numeric_state\n      entity_id: ").append(entity).append("\n      ").append(side).append(": ").append(threshold).append('\n')
        }
        if (triggers.isEmpty()) return refuse("правило без времени и условий: в HA ему не на что срабатывать")

        val action = StringBuilder()
        val domain = control.domain
        when (domain) {
            "select", "input_select" -> action.append("    - action: ").append(domain).append(".select_option\n      target:\n        entity_id: ").append(control.entityId)
                .append("\n      data:\n        option: ").append(quote(rule.value)).append('\n')
            "number", "input_number" -> {
                val number = rule.value.replace(',', '.').toBigDecimalOrNull() ?: return refuse("значение «${rule.value}» — не число")
                val n = number.toDouble()
                if (control.min?.let { n < it - 1e-9 } == true || control.max?.let { n > it + 1e-9 } == true)
                    return refuse("значение ${rule.value} вне пределов функции «${control.label}»")
                action.append("    - action: ").append(domain).append(".set_value\n      target:\n        entity_id: ").append(control.entityId)
                    .append("\n      data:\n        value: ").append(number.stripTrailingZeros().toPlainString()).append('\n')
            }
            "switch", "input_boolean", "automation" -> {
                if (rule.value != "on" && rule.value != "off") return refuse("для «вкл/выкл» нужно значение on или off")
                action.append("    - action: ").append(domain).append(".turn_").append(rule.value).append("\n      target:\n        entity_id: ").append(control.entityId).append('\n')
            }
            else -> return refuse("сущностью ${control.entityId} панель управлять не умеет")
        }

        val text = buildString {
            append("# Энергоцентр: ").append(rule.name.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("")).append(". Создаётся выключенной: проверьте и включите в Home Assistant.\n")
            append("- id: ").append(quote("energy_center_" + rule.id.filter { it.isLetterOrDigit() || it == '_' })).append('\n')
            append("  alias: ").append(quote("Энергоцентр: " + rule.name)).append('\n')
            append("  initial_state: false\n")
            append("  mode: single\n")
            append("  triggers:\n").append(triggers)
            if (conditions.isNotEmpty()) append("  conditions:\n").append(conditions)
            append("  actions:\n").append(action)
        }
        return Result(text, null)
    }

    /** Имя сущности Home Assistant: вставляется в текст без кавычек — поэтому только такого вида. */
    private val ENTITY = Regex("[a-z0-9_]+\\.[a-z0-9_]+")

    /** Строка YAML в двойных кавычках: обратная косая, кавычка и переводы строки экранируются. */
    fun quote(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t").replace("\u2028", "\\L").replace("\u2029", "\\P").replace("\u0085", "\\N") + "\""
}
