package com.example.smarthomedashboard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * Аудит «Энергоцентра», этап D: правила планшета и сервера. Модель правила без молчаливых исправлений, разрешение по
 * версии, случай окна (перезапуск, повторный час), арбитраж групп, ручной приоритет и компилятор YAML.
 * Только синтетические данные; блокировка A на исполнение в сборке не снимается.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterAuditDTest {
    private val priority = EnergyControlConfig("p", EnergyControlConfig.Kind.PRIORITY, "Приоритет", "select.priority")
    private val target = EnergyControlConfig("t", EnergyControlConfig.Kind.TARGET_SOC, "Цель", "number.target")
    private val force = EnergyControlConfig("f", EnergyControlConfig.Kind.FORCE_CHARGE, "Заряд от сети", "switch.force")
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val minute = 60_000L
    private val hour = 3_600_000L
    /** 05.01.1970 — понедельник. */
    private fun wall(day: Int, h: Int, m: Int = 0) = (4 + day) * 86_400_000L + h * hour + m * minute

    private fun rule(from: Int = 0, to: Int = 0, days: Int = 0, conditions: List<EnergyRuleConfig.Condition> = emptyList(), control: String = "p",
                     value: String = "UTI", id: String = "r1") =
        EnergyRuleConfig(id, "Правило $id", fromMinute = from, toMinute = to, days = days, conditions = conditions, controlId = control, value = value, cooldownMin = 1).armedNow()

    private fun config(vararg rules: EnergyRuleConfig) = EnergyConfig(controls = listOf(priority, target, force), rules = rules.toList(),
        smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "A", armedDevice = "dev"))

    private fun state(soc: Double = 50.0, grid: String = "V01") = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario(grid), 0, EnergyMemory(), 0, 0)
        .let { s -> s.copy(demo = false, battery = s.battery.copy(soc = EnergyMeasure(soc, quality = EnergyQuality.VALID))) }

    private fun ready(a: EnergyAutomation = EnergyAutomation()) = a.apply { load(null) }

    private fun due(a: EnergyAutomation, c: EnergyConfig, s: EnergyState, now: Long, wall: Long) =
        a.due(c, s, "A", now, wall, utc, device = "dev", entityState = { "off" })

    // ---- Модель правила (EC-AUD-008) ----

    @Test fun badHoursThresholdsAndUnknownConditionsAreNotSilentlyWidened() {
        val raw = JSONObject().put("id", "x").put("name", "X").put("armed", true).put("from_min", 1_500).put("to_min", "abc")
            .put("control", "p").put("value", "UTI")
            .put("conditions", JSONArray().put(JSONObject().put("what", "soc").put("below", true).put("value", "много"))
                .put(JSONObject().put("what", "moon").put("below", true).put("value", 3)))
        val rule = EnergyRuleConfig.fromJson(raw)!!
        assertTrue(rule.damaged, rule.damaged.contains("неверное время") && rule.damaged.contains("не число") && rule.damaged.contains("moon"))
        assertFalse("повреждённое правило не исполняется", rule.effectiveArmed)
        assertNotNull(rule.problem(config()))
        // Незнакомое условие сохраняется при записи — его не выбросили молча.
        val saved = EnergyConfig.fromJson(JSONObject().put("rules", JSONArray().put(raw))).toJson().getJSONArray("rules").getJSONObject(0)
        assertEquals(2, saved.getJSONArray("conditions").length())
        // Ни одно правило с ошибкой не попадает в исполнение: «весь день без условия» не возникает.
        val a = ready()
        assertTrue(due(a, config(rule), state(), 2 * hour, wall(0, 12)).isEmpty())
    }

    @Test fun permissionBelongsToRuleVersion() {
        val armed = rule(from = 6 * 60, to = 8 * 60, conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 40.0)))
        assertTrue(armed.effectiveArmed)
        val changed = armed.copy(value = "SOL")
        assertFalse("смысл изменился — разрешение не действует", changed.effectiveArmed)
        assertTrue("имя — не смысл", armed.copy(name = "Другое").effectiveArmed)
        // Пауза — часть смысла: короче пауза, чаще команды (перепроверка EC-REV-007, изменено намеренно).
        assertFalse(armed.copy(cooldownMin = armed.cooldownMin + 30).effectiveArmed)
        // Старое разрешение без версии (до исправления) — не разрешение.
        assertFalse(armed.copy(armedHash = "").effectiveArmed)
        // Временное действие у правила планшета разрешить нельзя: предел должен быть в HA.
        assertNotNull(rule(control = "f", value = "on").problem(config()))
        assertNull(rule(control = "f", value = "off").problem(config()))
    }

    // ---- Планировщик (EC-AUD-012) ----

    @Test fun mondayRuleWithGridAndPvHonoursAllConditions() {
        val monday = rule(from = 6 * 60, to = 8 * 60, days = 1, conditions = listOf(
            EnergyRuleConfig.Condition(EnergyRuleConfig.GRID, below = false, value = 0.5),
            EnergyRuleConfig.Condition(EnergyRuleConfig.PV, below = false, value = 700.4)))
        val c = config(monday)
        val sunny = state()   // V01: сеть есть, солнце 2840 Вт
        val a = ready()
        assertTrue("отсрочка после запуска", due(a, c, sunny, 0, wall(0, 7)).isEmpty())
        assertEquals(1, due(a, c, sunny, 2 * minute, wall(0, 7)).size)
        assertTrue("вторник", due(ready(), c, sunny, 2 * minute, wall(1, 7)).let { ready().let { b -> due(b, c, sunny, 0, wall(1, 7)); due(b, c, sunny, 2 * minute, wall(1, 7)) } }.isEmpty())
        val noGrid = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V05"), 0, EnergyMemory(), 0, 0).copy(demo = false)
        val b = ready(); due(b, c, noGrid, 0, wall(0, 7))
        assertTrue("нет сети — не срабатывает при любом триггере", due(b, c, noGrid, 2 * minute, wall(0, 7)).isEmpty())
    }

    @Test fun restartInsideWindowAndRepeatedDstHourDoNotRepeatAction() {
        val night = rule(from = 23 * 60, to = 6 * 60, conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 60.0)))
        val c = config(night)
        val a = ready()
        due(a, c, state(40.0), 0, wall(0, 23, 30))
        val first = due(a, c, state(40.0), 2 * minute, wall(0, 23, 32)).single()
        a.outcome(first, null, 2 * minute, wall(0, 23, 32))
        val saved = a.save()
        // Перезапуск в том же окне после полуночи: случай тот же — повтора нет.
        val again = EnergyAutomation().apply { load(saved) }
        due(again, c, state(40.0), 0, wall(1, 2))
        assertTrue(due(again, c, state(40.0), 2 * minute, wall(1, 2)).isEmpty())
        // Повторный час при переводе часов назад (Европа/Берлин, 27.10.2024): тот же случай окна.
        val berlin = TimeZone.getTimeZone("Europe/Berlin")
        val firstPass = 1_729_990_800_000L   // 2024-10-27 02:00 CEST
        val secondPass = firstPass + hour     // 2024-10-27 02:00 CET
        val cal1 = java.util.Calendar.getInstance(berlin).apply { timeInMillis = firstPass }
        val cal2 = java.util.Calendar.getInstance(berlin).apply { timeInMillis = secondPass }
        val windowed = rule(from = 60, to = 4 * 60)
        assertEquals(EnergyAutomation.occurrence(windowed, cal1, 120), EnergyAutomation.occurrence(windowed, cal2, 120))
        // Новый эпизод: условия перестали выполняться и снова выполнились — новое действие (после паузы).
        due(again, c, state(80.0), 3 * minute, wall(1, 2, 1))
        assertEquals(1, due(again, c, state(40.0), 5 * minute, wall(1, 2, 3)).size)
    }

    @Test fun refusalDoesNotSpendRuleAndAlreadySetDoes() {
        val c = config(rule(conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 60.0))))
        val a = ready(); due(a, c, state(40.0), 0, wall(0, 12))
        val d = due(a, c, state(40.0), 2 * minute, wall(0, 12)).single()
        a.outcome(d, "Нет связи с Home Assistant", 2 * minute, wall(0, 12))
        assertTrue("повтор не раньше паузы отказа", due(a, c, state(40.0), 3 * minute, wall(0, 12, 1)).isEmpty())
        val retry = due(a, c, state(40.0), 2 * minute + EnergyAutomation.RETRY_MS, wall(0, 12, 6)).single()
        a.outcome(retry, EnergyAutomation.ALREADY, 2 * minute + EnergyAutomation.RETRY_MS, wall(0, 12, 6))
        assertTrue("«уже установлено» — случай окна выполнен", due(a, c, state(40.0), 20 * minute, wall(0, 12, 20)).isEmpty())
    }

    @Test fun twoRulesOneGroupAndManualCommandDoNotFight() {
        val low = rule(id = "a", conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 60.0)), value = "UTI")
        val other = rule(id = "b", conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 70.0)), value = "SBU")
        for (order in listOf(listOf(low, other), listOf(other, low))) {
            val c = config(*order.toTypedArray())
            val a = ready(); due(a, c, state(40.0), 0, wall(0, 12))
            val first = due(a, c, state(40.0), 2 * minute, wall(0, 12)).single()
            assertEquals(order.first().id, first.rule.id)
            a.outcome(first, null, 2 * minute, wall(0, 12))
            // Группа занята первым правилом до конца его окна: второе не возвращает прежний режим.
            assertTrue(due(a, c, state(40.0), 30 * minute, wall(0, 12, 30)).none { it.rule.id != first.rule.id })
        }
        // Ручная команда важнее: правила этой группы ждут.
        val c = config(low)
        val a = ready(); due(a, c, state(40.0), 0, wall(0, 12))
        a.manual(priority.kind.group, wall(0, 12))
        assertTrue(due(a, c, state(40.0), 2 * minute, wall(0, 12, 1)).isEmpty())
        assertEquals(1, due(a, c, state(40.0), 3 * hour, wall(0, 14, 30)).size)
    }

    @Test fun localRuleWaitsWhileItsServerAutomationIsOnAndOtherTabletIsIdle() {
        val migrated = rule().copy(haAutomation = "automation.night").armedNow()
        val c = config(migrated)
        val a = ready(); a.due(c, state(), "A", 0, wall(0, 12), utc, "dev") { "on" }
        assertTrue("серверная автоматизация ещё включена", a.due(c, state(), "A", 2 * minute, wall(0, 12), utc, "dev") { "on" }.isEmpty())
        assertTrue("её состояние неизвестно — тоже ждём", a.due(c, state(), "A", 2 * minute, wall(0, 12), utc, "dev") { null }.isEmpty())
        assertEquals(1, a.due(c, state(), "A", 2 * minute, wall(0, 12), utc, "dev") { "off" }.size)
        // Другой планшет (копия настроек) и планшет без привязки — не исполняют.
        assertNotNull(EnergyAutomation().idleReason(c, state(), "A", "other"))
        assertNotNull(EnergyAutomation().idleReason(c.copy(smart = c.smart.copy(armedDevice = "")), state(), "A", "dev"))
        // До чтения сохранённого состояния правила молчат.
        val fresh = EnergyAutomation()
        assertTrue(fresh.due(c, state(), "A", 10 * minute, wall(0, 12), utc, "dev") { "off" }.isEmpty())
    }

    @Test fun faultyGridIsNeitherPresentNorAbsentForRules() {
        val faulty = state().let { it.copy(grid = it.grid.copy(status = EnergyState.GridStatus.FAULTY)) }
        assertFalse(EnergyAutomation.holds(EnergyRuleConfig.Condition(EnergyRuleConfig.GRID, false, 0.5), faulty))
        assertFalse(EnergyAutomation.holds(EnergyRuleConfig.Condition(EnergyRuleConfig.GRID, true, 0.5), faulty))
    }

    // ---- Компилятор YAML (EC-AUD-007, 013) ----

    private fun yamlConfig(rule: EnergyRuleConfig, roles: Map<String, EnergyConfig.Role> = mapOf(
        EnergyRoles.GRID_PRESENT to EnergyConfig.Role(EnergyRoles.GRID_PRESENT, listOf(EnergyConfig.Source("binary_sensor.grid"))),
        EnergyRoles.PV_POWER to EnergyConfig.Role(EnergyRoles.PV_POWER, listOf(EnergyConfig.Source("sensor.pv"))),
        EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc"))))) =
        config(rule).copy(roles = roles)

    @Test fun yamlKeepsMondayGridAndExactThresholdWithAnd() {
        val monday = rule(from = 6 * 60, to = 8 * 60, days = 1, conditions = listOf(
            EnergyRuleConfig.Condition(EnergyRuleConfig.GRID, below = false, value = 0.5),
            EnergyRuleConfig.Condition(EnergyRuleConfig.PV, below = false, value = 700.4)), value = "SBU \"night\"")
        val result = EnergyYaml.compile(monday, yamlConfig(monday)) { if (it == "sensor.pv") "kW" else null }
        val text = result.text!!
        assertTrue(text, text.contains("initial_state: false"))
        assertTrue("день недели не потерян", text.contains("weekday: [mon]"))
        assertTrue("сеть — и условием, не только триггером", text.contains("condition: state\n      entity_id: binary_sensor.grid\n      state: \"on\""))
        assertTrue("порог в единице датчика и без округления", text.contains("above: 0.7004"))
        assertEquals("условие PV и как триггер, и как условие", 2, Regex("above: 0.7004").findAll(text).count())
        assertTrue("кавычки экранированы", text.contains("option: \"SBU \\\"night\\\"\""))
        assertTrue(text.contains("after: \"06:00:00\"") && text.contains("before: \"08:00:00\""))
    }

    @Test fun yamlOvernightWindowKeepsDayOfStart() {
        val friday = rule(from = 23 * 60, to = 6 * 60, days = 1 shl 4, conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 40.0)))
        val text = EnergyYaml.compile(friday, yamlConfig(friday)) { "%" }.text!!
        assertTrue(text, text.contains("after: \"23:00:00\"\n          weekday: [fri]"))
        assertTrue(text.contains("before: \"06:00:00\"\n          weekday: [sat]"))
    }

    @Test fun yamlRefusesWhatHaCannotRepeat() {
        val soc = rule(conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 40.0)))
        val base = yamlConfig(soc)
        fun refusal(c: EnergyConfig, units: (String) -> String? = { "%" }) = EnergyYaml.compile(soc, c, units).refusal
        assertNotNull("атрибут", refusal(base.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.bms", attribute = "soc"))))))
        assertNotNull("обратный знак", refusal(base.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc", invert = true))))))
        assertNotNull("резерв", refusal(base.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc"), EnergyConfig.Source("sensor.soc2"))))))
        assertNotNull("свой контроль свежести", refusal(base.withRole(EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc")),
            fresh = EnergyConfig.Freshness(heartbeat = "binary_sensor.hb")))))
        assertNotNull("несколько АКБ", refusal(base.copy(batteries = listOf(EnergyConfig.Battery("b1"), EnergyConfig.Battery("b2")))))
        assertNotNull("единица неизвестна", refusal(base) { null })
        // Солнце суммой входов — нужен готовый датчик.
        val pv = rule(conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.PV, false, 500.0)))
        assertNotNull(EnergyYaml.compile(pv, config(pv)) { "W" }.refusal)
        // Запрещённая функция и правило без времени и условий.
        val banned = config(soc).copy(controls = listOf(priority.copy(policy = EnergyPolicy.FORBIDDEN)))
        assertNotNull(EnergyYaml.compile(soc, banned) { "%" }.refusal)
        val empty = rule()
        assertNotNull(EnergyYaml.compile(empty, config(empty)) { "%" }.refusal)
        assertNull(refusal(base))
    }

    /** Тексты для проверки на стенде HA (load-only, `check_config`): build/reports/energy-yaml/automations.yaml. */
    @Test fun writeYamlSamplesForStandCheck() {
        val monday = rule(id = "monday", from = 6 * 60, to = 8 * 60, days = 1, conditions = listOf(
            EnergyRuleConfig.Condition(EnergyRuleConfig.GRID, below = false, value = 0.5),
            EnergyRuleConfig.Condition(EnergyRuleConfig.PV, below = false, value = 700.4)), value = "SBU \"night\"")
        val night = rule(id = "night", from = 23 * 60, to = 6 * 60, days = 1 shl 4, conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 40.0)))
        val target = rule(id = "target", conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, false, 90.0)), control = "t", value = "80.5")
        val texts = listOf(monday, night, target).map { r -> EnergyYaml.compile(r, yamlConfig(r)) { if (it == "sensor.pv") "kW" else "%" }.text!! }
        val dir = java.io.File("build/reports/energy-yaml").apply { mkdirs() }
        java.io.File(dir, "automations.yaml").writeText(texts.joinToString("\n"))
    }
}
