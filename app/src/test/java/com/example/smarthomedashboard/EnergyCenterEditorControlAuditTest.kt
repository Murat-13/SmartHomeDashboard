package com.example.smarthomedashboard

import com.example.smarthomedashboard.data.TileEntity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TimeZone

/** Аудит 02.12.2026: редактор и управление «Энергоцентра» (управление — за блокировкой A, проверяется синтетически). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EnergyCenterEditorControlAuditTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val utc = TimeZone.getTimeZone("UTC")

    private fun tile(config: String) = TileEntity("ec1", EnergyConfig.TYPE, "grid", "Энергоцентр", 0, 0, 1, 1, config = config)

    @Test fun newerVersionTileStaysReadOnlyAfterRotation() {
        val newer = JSONObject().put(EnergyConfig.KEY, JSONObject().put("version", EnergyConfig.VERSION + 5).put("system_id", "main")).toString()
        val original = tile(newer)
        val draft = EnergyDraft(original)
        assertNotNull(draft.validationError())
        val restored = EnergyDraft.restore(draft.saveState(), original)!!
        assertNotNull("После поворота плитка более новой версии по-прежнему не сохраняется", restored.validationError())
    }

    @Test fun untouchedDraftIsNotDirtyAfterRotation() {
        // Старая плитка без полей этапа F: перевод в JSON и обратно дописал бы их — выход спрашивал бы о несуществующих правках.
        val original = tile(JSONObject().put(EnergyConfig.KEY, JSONObject().put("system_id", "main")).toString())
        val draft = EnergyDraft(original)
        assertFalse(draft.isDirty)
        assertFalse(EnergyDraft.restore(draft.saveState(), original)!!.isDirty)
        // Правка переживает поворот.
        draft.update { it.copy(inverterName = "Мой инвертор") }
        val edited = EnergyDraft.restore(draft.saveState(), original)!!
        assertTrue(edited.isDirty)
        assertEquals("Мой инвертор", edited.config.inverterName)
    }

    @Test fun editorRefusesValuesThatLoadingWouldDiscard() {
        val draft = EnergyDraft(tile(JSONObject().put(EnergyConfig.KEY, JSONObject()).toString()))
        draft.update { it.copy(grid = it.grid.copy(nominalV = 0.0)) }
        assertNotNull(draft.validationError())
        draft.update { it.copy(grid = it.grid.copy(nominalV = 230.0), ratedPowerW = 2e7) }
        assertNotNull(draft.validationError())
    }

    // ---- Команды ----

    private class World {
        val states = mutableMapOf("select.mode" to "a", "sensor.soc" to "60", "sensor.grid" to "230", "sensor.fault" to "0")
        val source = object : EnergyInputs {
            override val timed get() = false
            override fun now() = 0L
            override val connected = true
            override val synced = true
            override fun state(id: String) = states[id]
            override fun attributes(id: String) = if (id == "select.mode") JSONObject().put("options", JSONArray(listOf("a", "b"))) else null
            override fun stale(id: String) = false
            override fun updatedAt(id: String): Long? = null
        }
        val control = EnergyControlConfig("p", EnergyControlConfig.Kind.DAY_NIGHT, "Режим", "select.mode")
        val config = EnergyConfig(controls = listOf(control), roles = mapOf(
            EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc"))),
            EnergyRoles.GRID_VOLTAGE to EnergyConfig.Role(EnergyRoles.GRID_VOLTAGE, listOf(EnergyConfig.Source("sensor.grid")))))
        fun commands(sent: Boolean) = EnergyCommands(
            send = { _, _, _, _, _ -> sent }, inputs = { source }, writeBlockedReason = null, server = { "A" }, wallNow = { 1_000L },
            state = { EnergyModel.compute(config, EnergyTelemetry.read(config, source, EnergySourceMemory(), 0), EnergyMemory(), 0, 0) })
    }

    @Test fun commandThatWasNotSentIsNotReportedAsSent() {
        val w = World()
        assertNull("Ушла — отказа нет", w.commands(sent = true).execute(w.config, w.control, "b", "test"))
        val cmd = w.commands(sent = false)
        assertNotNull("Не ушла — автоматика должна узнать отказ и повторить", cmd.execute(w.config, w.control, "b", "test"))
        assertEquals(EnergyCommands.Phase.FAILED, cmd.status("main", w.control)?.phase)
    }

    // ---- Автоматика ----

    private val priority = EnergyControlConfig("p", EnergyControlConfig.Kind.PRIORITY, "Приоритет", "select.priority")
    private fun rule(value: String = "UTI") = EnergyRuleConfig("r1", "Правило", fromMinute = 0, toMinute = 0,
        conditions = listOf(EnergyRuleConfig.Condition(EnergyRuleConfig.SOC, true, 60.0)), controlId = "p", value = value, cooldownMin = 1).armedNow()
    private fun config(vararg rules: EnergyRuleConfig, controls: List<EnergyControlConfig> = listOf(priority)) = EnergyConfig(controls = controls, rules = rules.toList(),
        smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "A", armedDevice = "dev"))
    private fun state() = EnergyDemo.state(EnergyConfig(), EnergyDemo.scenario("V01"), 0, EnergyMemory(), 0, 0)
        .let { s -> s.copy(demo = false, battery = s.battery.copy(soc = EnergyMeasure(40.0, quality = EnergyQuality.VALID))) }
    private fun due(a: EnergyAutomation, c: EnergyConfig, now: Long, wall: Long) = a.due(c, state(), "A", now, wall, utc, device = "dev", entityState = { "off" })

    @Test fun manualCommandStillWinsAfterRestart() {
        val c = config(rule())
        val wall = 10 * 86_400_000L
        val a = EnergyAutomation().apply { load(null) }
        a.manual(EnergyControlConfig.Kind.PRIORITY.group, wall)
        val again = EnergyAutomation().apply { load(a.save()) }
        due(again, c, 0, wall + 10 * minute)
        assertTrue("Ручной выбор владельца держится и после перезапуска", due(again, c, 2 * minute, wall + 12 * minute).isEmpty())
        // После удержания правило снова действует.
        due(again, c, 3 * minute, wall + 3 * hour)
        assertEquals(1, due(again, c, 5 * minute, wall + 3 * hour + 2 * minute).size)
    }

    @Test fun newerVersionTileIdlesAutomation() {
        assertNotNull(EnergyAutomation().apply { load(null) }.idleReason(config(rule()).copy(readOnly = true), state(), "A", "dev"))
    }

    // ---- YAML ----

    private fun yaml(c: EnergyConfig, r: EnergyRuleConfig) = EnergyYaml.compile(r, c.copy(roles = mapOf(
        EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc")))))) { "%" }

    @Test fun yamlKeepsPanelSafetyRules() {
        val ok = rule()
        assertNotNull(yaml(config(ok), ok).text)
        val forbidden = priority.copy(policy = EnergyPolicy.FORBIDDEN)
        assertNotNull("запрещённая функция", yaml(config(ok, controls = listOf(forbidden)), ok).refusal)
        val bms = priority.copy(entityId = "select.jk_bms_mode")
        assertNotNull("запись в BMS", yaml(config(ok, controls = listOf(bms)), ok).refusal)
        val crafted = priority.copy(entityId = "select.x\n  - action: switch.turn_on")
        assertNotNull("имя сущности с переводом строки", yaml(config(ok, controls = listOf(crafted)), ok).refusal)
        val current = EnergyControlConfig("p", EnergyControlConfig.Kind.CHARGE_CURRENT, "Ток", "number.charge_current", max = 60.0)
        val big = rule(value = "200")
        assertNotNull("значение выше предела функции", yaml(config(big, controls = listOf(current)), big).refusal)
        val name = rule().copy(name = "Ночь\r  - action: x")
        val text = yaml(config(name), name.armedNow()).text!!
        assertFalse("перевод каретки в имени не начинает новую строку YAML", text.contains("\r"))
    }
}
