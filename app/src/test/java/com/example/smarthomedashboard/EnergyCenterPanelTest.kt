package com.example.smarthomedashboard

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.example.smarthomedashboard.data.TileEntity
import com.example.smarthomedashboard.data.TileManager
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

// «Энергоцентр» на настоящей панели: MainActivity, контроллер, ViewModel и клиент HA с записывающим сокетом (сети нет).
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], shadows = [PanelSessionResources::class])
@LooperMode(LooperMode.Mode.PAUSED)
class EnergyCenterPanelTest {
    private val activity by lazy { Robolectric.buildActivity(MainActivity::class.java).get().apply { pinGestureFixture(this) } }
    private val manager by lazy { TileManager(activity) }
    private val panel by lazy { FrameLayout(activity) }
    private val viewModel get() = MainActivity::class.java.getDeclaredMethod("getViewModel").apply { isAccessible = true }.invoke(activity) as MainViewModel
    private val controller get() = MainActivity::class.java.getDeclaredMethod("getPanelController").apply { isAccessible = true }.invoke(activity) as DashboardPanelController
    private val state get() = ReflectionHelpers.getField<MutableStateFlow<MainUiState>>(viewModel, "_uiState")
    private val socket = RecordingSocket()

    private class RecordingSocket : WebSocket {
        val messages = mutableListOf<JSONObject>()
        override fun request() = Request.Builder().url("http://localhost/test-only").build()
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { messages.add(JSONObject(text)); return true }
        override fun send(bytes: ByteString): Boolean = error("Unexpected binary message")
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }

    @Before fun noSession() { PinSecurityUi.session.revoke(); PanelAlerts.enabled = false }
    @After fun cleanup() {
        PinSecurityUi.session.revoke()
        PanelMotion.dimmed = false
        PanelAlerts.enabled = true
    }

    private val priority = EnergyControlConfig("p", EnergyControlConfig.Kind.PRIORITY, "Приоритет питания", "select.ec_priority", policy = EnergyPolicy.CONFIRM,
        optionLabels = mapOf("SBU" to "Солнце → АКБ → Сеть"))

    private fun energyConfig(base: EnergyConfig = EnergyConfig(batteries = listOf(EnergyConfig.Battery(capacityKwh = 15.0)), controls = listOf(priority))) =
        base.copy(roles = base.catalog().associate { it.id to EnergyConfig.Role(it.id, listOf(EnergyConfig.Source("sensor.ec_${it.id}"))) })

    private val values = mapOf("grid_voltage" to "230", "grid_power" to "0", "grid_frequency" to "50", "pv_power" to "2840", "pv1_voltage" to "200",
        "pv2_voltage" to "199", "house_power" to "1620", "house_voltage" to "230", "house_frequency" to "50", "bat_power" to "1100", "bat_voltage" to "52.8",
        "bat_soc" to "78", "inv_mode" to "Solar", "inv_fault" to "0", "bat_fault" to "0").mapKeys { "sensor.ec_${it.key}" } +
        mapOf("select.ec_priority" to "SBU", "sensor.inv_pv_power" to "3200", "sensor.inv_load_power" to "3850")

    private fun attributes(id: String) = if (id == "select.ec_priority") JSONObject().put("options", JSONArray(listOf("SBU", "UTI", "SOL"))) else JSONObject()

    private fun open(config: EnergyConfig = energyConfig(), extraTiles: List<TileEntity> = emptyList(), allowSyntheticWrites: Boolean = false) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        activity.setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        activity.resources.displayMetrics.widthPixels = 1920
        activity.resources.displayMetrics.heightPixels = 1200
        val inverter = InverterModernConfig().let { c -> c.withRow(c.row(InverterModernConfig.ROLE_PV_POWER)!!.copy(entityId = "sensor.inv_pv_power"))
            .let { it.withRow(it.row(InverterModernConfig.ROLE_LOAD_POWER)!!.copy(entityId = "sensor.inv_load_power")) } }
        manager.saveTiles(listOf(
            TileEntity("ec", EnergyConfig.TYPE, "grid", "Энергоцентр", 40, 140, 1, 1, config = config.writeTo(EnergyConfig.newTileConfig())),
            TileEntity("inv", InverterModernConfig.TYPE, "grid", "Инвертор", 1100, 140, 1, 1, config = inverter.writeTo(InverterModernConfig.newTileConfig()))) + extraTiles)
        ReflectionHelpers.setField(activity, "tileManager", manager)
        ReflectionHelpers.setField(activity, "bottomPanel", panel)
        ReflectionHelpers.setField(activity, "dimOverlay", View(activity).apply { visibility = View.GONE })
        ReflectionHelpers.setField(activity, "yandexWeatherManager", YandexWeatherManager(activity))
        val root = FrameLayout(activity)
        root.addView(panel)
        activity.window.setContentView(root)
        ReflectionHelpers.setField(activity.delegate, "mSubDecorInstalled", true)
        ReflectionHelpers.setField(activity.delegate, "mWindow", activity.window)
        val client = HomeAssistantWebSocket("http://localhost/test-only", "test-token", { _, _, _ -> }, {}, {})
        ReflectionHelpers.setField(client, "authenticated", true)
        ReflectionHelpers.setField(client, "webSocket", socket)
        ArchitectureTestAccess.setField(viewModel, "webSocket", client)
        if (allowSyntheticWrites) {
            viewModel.energy.commands = EnergyCommands(
                send = viewModel::callService,
                inputs = { EnergyInputs.from(viewModel.uiState.value.haSession, viewModel.devices) },
                writeBlockedReason = null,
                state = { id -> viewModel.energy.find(id)?.state },
                server = { "synthetic" }
            )
        }
        viewModel.energy.io = Executor { it.run() }
        state.value = state.value.copy(haSession = HaSession(connected = true))
        // Как настоящий HA: снимок несёт last_updated — без него свежесть не подтверждена (EC-AUD-001).
        viewModel.onStatesSnapshot(values.map { (id, v) -> HaEntityState(id, v, attributes(id), HaStateTimes(updated = System.currentTimeMillis())) })
        state.value = state.value.copy(haSession = HaSession(connected = true, synced = true))
        ArchitectureTestAccess.methods(activity).single { it.name == "refreshBottomPanel" && it.parameterTypes.isEmpty() }.apply { isAccessible = true }.invoke(activity)
        layout()
    }

    private fun layout() {
        for (i in 0 until panel.childCount) {
            val v = panel.getChildAt(i)
            v.measure(View.MeasureSpec.makeMeasureSpec(v.layoutParams.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(v.layoutParams.height, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, v.layoutParams.width, v.layoutParams.height)
        }
    }

    private fun advance(ms: Long) {
        var left = ms
        while (left > 0) { val step = minOf(16L, left); shadowOf(Looper.getMainLooper()).idleFor(step, TimeUnit.MILLISECONDS); left -= step }
    }

    private fun tile(): FrameLayout = panel.findViewWithTag("ec")
    private fun card(): EnergyCenterCard = tile().findViewWithTag("ec_compact")
    private fun expanded() = controller.modernExpansion.card as? EnergyExpandedCard
    private fun event(id: String, value: String) { viewModel.onEntityStateChanged(id, value, attributes(id)); controller.renderEntityState(id, value) }
    private fun calls() = socket.messages.filter { it.optString("type") == "call_service" }
    private fun labels() = card().flow.labels.map { it.text }

    private fun tap(view: View) {
        val time = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEachIndexed { i, action ->
            val e = MotionEvent.obtain(time, time + i, action, 20f, 20f, 0)
            try { view.dispatchTouchEvent(e) } finally { e.recycle() }
        }
    }

    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is android.view.ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun openExpanded(tileId: String = "ec"): EnergyExpandedCard {
        tap(panel.findViewWithTag(tileId))
        advance(700)
        return checkNotNull(expanded()) { "раскрытая карточка не открылась" }
    }

    @Test fun tileShowsLiveDataNextToOldInverterTileAndFollowsEvents() {
        open()
        assertTrue(labels().toString(), labels().containsAll(listOf("СЕТЬ ЕСТЬ", "2,84 кВт", "1,62 кВт", "78%", "+1,10 кВт")))
        assertFalse("живые данные — без пометки «ДЕМО»", "ДЕМО" in labels())
        // Старая плитка «Инвертор» рядом работает как раньше.
        val old = panel.findViewWithTag<FrameLayout>("inv").findViewWithTag<InverterModernCard>("inv_compact")
        assertEquals(3200.0, old.flow.boundSnapshot!!.solar!!, 0.0)
        val oldBinds = old.binds
        event("sensor.ec_grid_voltage", "0")
        event("sensor.ec_bat_power", "-1500")
        assertTrue(labels().toString(), "СЕТИ НЕТ" in labels() && "−1,50 кВт" in labels())
        assertEquals("чужая плитка от событий «Энергоцентра» не перерисовывается", oldBinds, old.binds)
        event("sensor.ec_bat_soc", "unavailable")
        assertTrue(card().flow.socFill < 0f)
        assertTrue(calls().isEmpty())
        // Запись и оповещения ведёт одна система, а не плитка.
        assertNotNull(viewModel.energy.find("main"))
    }

    @Test fun overviewShowsOnlySelectedPeopleWithCurrentHomeStatus() {
        val config = energyConfig()
        open(config.copy(display = config.display.copy(showPeopleAtHome = true, homePersonIds = listOf("person.anna", "person.boris"))))
        fun person(id: String, status: String, name: String) {
            viewModel.onEntityStateChanged(id, status, JSONObject().put("friendly_name", name))
            controller.renderEntityState(id, status)
        }
        person("person.anna", "home", "Анна")
        person("person.boris", "work", "Борис")
        person("person.other", "home", "Другой человек")
        val expanded = openExpanded()
        val presence = expanded.findViewWithTag<View>("ec_x_home_presence")
        assertEquals(View.VISIBLE, presence.visibility)
        assertSame(expanded.flow.parent.parent, presence.parent)
        assertEquals(listOf("Дома", "А", "Анна", ""), texts(presence))

        person("person.anna", "not_home", "Анна")
        assertTrue("Никого из выбранных нет дома" in texts(presence))
        viewModel.onStatesSnapshot(listOf(HaEntityState("person.boris", "home", JSONObject().put("friendly_name", "Борис"))))
        controller.renderInitialStates(listOf("person.boris"))
        assertTrue("Борис" in texts(presence))
        assertFalse("Анна" in texts(presence))

        state.value = state.value.copy(haSession = HaSession())
        controller.renderSessionState()
        assertTrue("Нет связи с Home Assistant" in texts(presence))
        assertFalse("Борис" in texts(presence))
        assertTrue(calls().isEmpty())
    }

    @Test fun homePresenceIsHiddenByDefaultAndInDemo() {
        val config = energyConfig()
        open(config.copy(demo = config.demo.copy(enabled = true),
            display = config.display.copy(showPeopleAtHome = true, homePersonIds = listOf("person.anna"))))
        val presence = openExpanded().findViewWithTag<View>("ec_x_home_presence")
        assertEquals(View.GONE, presence.visibility)
        assertFalse(EnergyConfig.fromJson(JSONObject("""{"display":{"weather":true}}""")).display.showPeopleAtHome)
    }

    @Test fun tapOpensFiveTabsAndCloseButtonCollapses() {
        open()
        val x = openExpanded()
        assertEquals(EnergyExpandedCard.Tab.OVERVIEW, x.tab)
        assertEquals(EnergyState.GridStatus.PRESENT, x.flow.boundState!!.grid.status)
        assertTrue(texts(x).any { it.contains("Всего осталось") })
        EnergyExpandedCard.Tab.entries.forEach { tab ->
            x.findViewWithTag<View>("ec_x_tab_${tab.name.lowercase()}").performClick()
            advance(50)
            assertEquals(tab, x.tab)
        }
        // Диагностика показывает источник и качество каждой величины; события — журнал.
        x.select(EnergyExpandedCard.Tab.DIAGNOSTICS); advance(50)
        val diagnostics = texts(x)
        assertTrue(diagnostics.any { it.contains("Остаток баланса") } && diagnostics.any { it.contains("sensor.ec_grid_voltage") } && diagnostics.any { it == "+120 Вт" })
        // Вкладка запоминается: повторное раскрытие открывает ту же.
        x.select(EnergyExpandedCard.Tab.STATS); advance(50)
        x.findViewWithTag<View>("ec_x_close").performClick()
        advance(900)
        assertNull(expanded())
        assertEquals(EnergyExpandedCard.Tab.STATS, openExpanded().tab)
        // Событие HA обновляет раскрытую карточку и не закрывает её.
        event("sensor.ec_pv_power", "3000")
        assertEquals(3000.0, expanded()!!.flow.boundState!!.pv.power.value!!, 0.0)
        assertTrue(calls().isEmpty())
    }

    @Test fun commandGoesOutOnlyAfterConfirmationAndIsDoneOnlyAfterReadback() {
        open(allowSyntheticWrites = true)
        // Состояние системы посчитано (обязательные показания команды известны): первый проход хаба — до секунды.
        advance(1_100)
        val x = openExpanded()
        x.select(EnergyExpandedCard.Tab.CONTROL); advance(50)
        val option = x.findViewWithTag<View>("ec_x_btn_c_p_o_UTI")
        option.performClick(); advance(50)
        assertTrue("до подтверждения команда не уходит", calls().isEmpty())
        val dialog = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); advance(50)
        assertTrue(calls().isEmpty())
        x.findViewWithTag<View>("ec_x_btn_c_p_o_UTI").performClick(); advance(50)
        (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick(); advance(50)
        val call = calls().single()
        assertEquals("select", call.getString("domain"))
        assertEquals("select_option", call.getString("service"))
        assertEquals("UTI", call.getJSONObject("service_data").getString("option"))
        assertEquals("select.ec_priority", call.getJSONObject("service_data").getString("entity_id"))
        val commands = viewModel.energy.commands!!
        assertTrue(commands.busy("main", priority))
        assertEquals("факт не подменяется", "SBU", commands.current(priority))
        // Второе нажатие, пока ждём, — без второй команды.
        x.findViewWithTag<View>("ec_x_btn_c_p_o_SOL").performClick(); advance(50)
        assertEquals(1, calls().size)
        event("select.ec_priority", "UTI")
        // Факт раньше ответа HA: «выполнено» — только вместе с ответом (EC-AUD-009).
        assertEquals(EnergyCommands.Phase.WAITING, commands.status("main", priority)!!.phase)
        val handle = HomeAssistantWebSocket::class.java.getDeclaredMethod("handleMessage", HaInboundMessage::class.java).apply { isAccessible = true }
        handle.invoke(viewModel.getWebSocket(), HaInboundMessage.parse(JSONObject().put("id", call.getInt("id")).put("type", "result").put("success", true).toString()))
        advance(50)
        assertEquals(EnergyCommands.Phase.DONE, commands.status("main", priority)!!.phase)
        assertTrue(texts(x).any { it.contains("Выполнено") })
        assertEquals(1, calls().size)
    }

    @Test fun demoTileNeverTouchesHomeAssistant() {
        open(energyConfig().copy(demo = EnergyConfig.Demo(true, "V05")))
        assertTrue(labels().toString(), "ДЕМО" in labels() && "СЕТИ НЕТ" in labels())
        assertNull("у демонстрации нет записи, оповещений и автоматики", viewModel.energy.find("main"))
        val x = openExpanded()
        assertTrue(x.flow.boundState!!.demo)
        assertEquals(View.VISIBLE, x.findViewWithTag<View>("ec_x_demo").visibility)
        x.select(EnergyExpandedCard.Tab.CONTROL); advance(50)
        assertNull("в демонстрации кнопок команд нет", x.findViewWithTag<View>("ec_x_btn_c_p_o_UTI"))
        assertTrue(texts(x).any { it.contains("Демонстрация") })
        EnergyExpandedCard.Tab.entries.forEach { x.select(it); advance(50) }
        advance(3_000)
        assertTrue(calls().isEmpty())
        assertTrue(socket.messages.none { it.optString("type").startsWith("history") })
    }

    @Test fun hundredOpenCloseCyclesLeaveNoAnimatorsOrListeners() {
        open()
        openExpanded(); expanded()!!.findViewWithTag<View>("ec_x_close").performClick(); advance(900)
        val listeners = PanelMotion.count
        val overlayChildren = (activity.window.decorView as android.view.ViewGroup).childCount
        val flows = ArrayList<EnergyFlowView>()
        repeat(100) { i ->
            val x = openExpanded()
            flows += x.flow
            x.select(EnergyExpandedCard.Tab.entries[i % 5]); advance(32)
            x.findViewWithTag<View>("ec_x_close").performClick()
            advance(900)
            assertNull("цикл $i: карточка осталась", expanded())
        }
        assertEquals("слушатели затемнения не копятся", listeners, PanelMotion.count)
        assertTrue("аниматоры закрытых карточек остановлены", flows.none { it.animating })
        assertEquals(overlayChildren, (activity.window.decorView as android.view.ViewGroup).childCount)
        assertTrue(calls().isEmpty())
        // Плитка после всех циклов жива: данные доходят и при затемнённом экране (кадры при этом не рисуются — EnergyCenterVisualTest).
        PanelMotion.dimmed = true
        assertFalse(card().flow.animating)
        event("sensor.ec_pv_power", "500")
        assertEquals(500.0, card().flow.boundState!!.pv.power.value!!, 0.0)
    }

    @Test fun observationInterlockBlocksManualRulesAndPushBeforeTransport() {
        val automation = EnergyRuleConfig("server", "Серверное правило", executor = EnergyRuleConfig.Executor.HA, haAutomation = "automation.synthetic")
        val local = EnergyRuleConfig("r", "Ночной заряд", armed = true, controlId = priority.id, value = "UTI").armedNow()
        val base = energyConfig()
        val config = base.copy(
            smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "fake-instance",
                armedDevice = EnergyHub.deviceId(activity)),
            rules = listOf(local, automation),
            alerts = EnergyAlertConfig(pushService = "notify.synthetic").with(
                EnergyEvent.GRID_LOST, EnergyAlertRule(enabled = true, push = true)
            )
        )
        open(config)
        viewModel.energy.setInstance("fake-instance")
        event(automation.haAutomation, "on")
        val plant = checkNotNull(viewModel.energy.find(config.systemId))
        plant.automation.startupGraceMs = 0
        viewModel.energy.process(plant)
        advance(50)   // сохранённое состояние правил прочитано (этап D)
        assertEquals(local, plant.automation.due(config, checkNotNull(plant.state), viewModel.energy.instance,
            viewModel.energy.clock(), viewModel.energy.wallClock(), device = viewModel.energy.device).single().rule)
        val x = openExpanded()
        x.select(EnergyExpandedCard.Tab.CONTROL); advance(50)
        assertNull(x.findViewWithTag<View>("ec_x_btn_c_p_o_UTI"))
        assertNull(x.findViewWithTag<View>("ec_x_btn_rule_b_server_on"))
        assertTrue(texts(x).contains(checkNotNull(EnergyWritePolicy.blockedReason)))
        assertTrue(texts(x).contains("включена"))
        val commands = checkNotNull(viewModel.energy.commands)
        EnergyPolicy.entries.forEach { policy ->
            assertEquals(EnergyWritePolicy.blockedReason, commands.execute(config, priority.copy(policy = policy), "UTI", "вручную"))
        }
        val server = EnergyControlConfig("server", EnergyControlConfig.Kind.HA_AUTOMATION, "HA", automation.haAutomation)
        assertEquals(EnergyWritePolicy.blockedReason, commands.execute(config, server, "off", "вручную"))
        assertEquals(EnergyWritePolicy.blockedReason, commands.execute(config, priority, "UTI", "правило", automated = true))
        assertFalse(commands.anyPending)
        event("sensor.ec_grid_voltage", "0")
        viewModel.energy.process(plant)
        assertTrue(plant.alerts.active(EnergyEvent.GRID_LOST))
        assertTrue(calls().isEmpty())

        assertTrue(viewModel.commands.selectOption("select.ec_priority", "UTI"))
        assertEquals("select_option", calls().single().getString("service"))
    }

    @Test fun stopAutomationFromSecondTileDisarmsOnlyItsSystemWithoutCommands() {
        val local = EnergyRuleConfig("r", "Ночной заряд", armed = true, controlId = "p", value = "UTI")
        val server = EnergyRuleConfig("server", "Серверное правило", armed = true,
            executor = EnergyRuleConfig.Executor.HA, haAutomation = "automation.synthetic")
        val config = energyConfig().copy(smart = EnergyConfig.Smart(EnergyConfig.SmartMode.AUTO, localExecutor = true, armedInstance = "x"),
            rules = listOf(local, server))
        val monitor = config.copy(smart = EnergyConfig.Smart(), rules = emptyList())
        val sibling = TileEntity("ec2", EnergyConfig.TYPE, "grid", "Другое представление", 40, 740, 1, 1,
            config = monitor.writeTo(EnergyConfig.newTileConfig("""{"button_size":420,"widget_height":200}""")))
        val otherSystem = sibling.copy(id = "ec3", x = 500, config = config.copy(systemId = "another").writeTo(sibling.config))
        open(config, extraTiles = listOf(sibling, otherSystem))
        val x = openExpanded("ec2")
        x.select(EnergyExpandedCard.Tab.CONTROL); advance(50)
        x.findViewWithTag<View>("ec_x_btn_stop").performClick(); advance(50)
        val byId = manager.loadTiles().filter { it.type == EnergyConfig.TYPE }.associate { it.id to EnergyConfig.from(it.config) }
        assertFalse(byId.getValue("ec").hasLocalPermissions)
        assertFalse(byId.getValue("ec2").hasLocalPermissions)
        assertEquals(server, byId.getValue("ec").rules.single { it.id == server.id })
        assertTrue(byId.getValue("ec3").hasLocalPermissions)
        assertTrue(calls().isEmpty())
        assertNull(expanded()!!.findViewWithTag<View>("ec_x_btn_stop"))
    }
}

// Редактор «Энергоцентра» без PIN-шага: черновик, диалоги, запись только по «Сохранить».
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class EnergyCenterEditorTest {
    private val context = org.robolectric.RuntimeEnvironment.getApplication()
    private val manager = TileManager(context)
    private val model = MainViewModel()
    private val tile = TileEntity("ec", EnergyConfig.TYPE, "grid", "Энергоцентр", 10, 20, 1, 1, config = EnergyConfig.newTileConfig("""{"custom":"keep"}"""))

    @Before fun setUp() {
        val inverter = InverterModernConfig().let { c -> c.withRow(c.row(InverterModernConfig.ROLE_GRID_VOLTAGE)!!.copy(entityId = "sensor.grid_voltage")) }
        manager.saveTiles(listOf(tile, TileEntity("inv", InverterModernConfig.TYPE, "grid", "Инвертор", 400, 20, 1, 1, config = inverter.writeTo("{}"))))
        val now = HaStateTimes(updated = System.currentTimeMillis())
        model.onStatesSnapshot(listOf(HaEntityState("sensor.grid_voltage", "228", JSONObject().put("friendly_name", "Напряжение сети").put("unit_of_measurement", "V"), now),
            HaEntityState("sensor.pv_total", "1.5", JSONObject().put("friendly_name", "Солнце всего").put("unit_of_measurement", "kW"), now),
            HaEntityState("select.priority", "SBU", JSONObject().put("options", JSONArray(listOf("SBU", "UTI"))))))
        ReflectionHelpers.getField<MutableStateFlow<MainUiState>>(model, "_uiState").let { it.value = it.value.copy(haSession = HaSession(true, true)) }
        ReflectionHelpers.getField<MutableStateFlow<MainUiState>>(model, "_uiState").let { flow ->
            flow.value = flow.value.copy(singleStates = mapOf("sensor.grid_voltage" to "228", "sensor.pv_total" to "1.5", "select.priority" to "SBU"))
        }
        TileEditorPreviewSource.attach(model)
    }

    private fun open(): EnergyCenterEditorActivity = Robolectric.buildActivity(EnergyCenterEditorActivity::class.java,
        Intent(context, EnergyCenterEditorActivity::class.java).putExtra("tile_id", "ec")).create().get().also {
        idle()
        // Предпросмотр получает размер, как на экране: подписи схемы считаются по нему.
        it.preview.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
        it.preview.layout(0, 0, 960, 540)
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun saved() = EnergyConfig.from(manager.loadTiles().single { it.id == "ec" }.config)
    private fun AlertDialog.view(tag: String): View = window!!.decorView.findViewWithTag(tag)
    private fun latest() = (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).also { idle() }
    private fun root(activity: EnergyCenterEditorActivity): View = activity.findViewById(android.R.id.content)

    @Test fun elevenWattsNeedsExplicitCorrectionToElevenKilowatts() {
        val activity = open()
        val field = root(activity).findViewWithTag<EditText>("ec_rated")
        val fix = root(activity).findViewWithTag<TextView>("ec_rated_fix")
        val unit = root(activity).findViewWithTag<View>("ec_rated_unit")
        field.setText("11")
        assertEquals(11.0, activity.draft.config.ratedPowerW, 0.0)
        assertEquals(View.VISIBLE, fix.visibility)
        assertTrue(fix.text.contains("11 кВт"))
        unit.performClick()
        assertEquals("0.011", field.text.toString())
        assertEquals(11.0, activity.draft.config.ratedPowerW, 0.0)
        unit.performClick()
        fix.performClick()
        assertEquals("11", field.text.toString())
        assertEquals(View.GONE, fix.visibility)
        assertEquals(11000.0, activity.draft.config.ratedPowerW, 0.0)
        assertEquals(0.0, saved().ratedPowerW, 0.0)
        assertTrue(activity.save())
        assertEquals(11000.0, saved().ratedPowerW, 0.0)
        val again = open()
        assertEquals("11", root(again).findViewWithTag<EditText>("ec_rated").text.toString())
        root(again).findViewWithTag<View>("ec_rated_unit").performClick()
        assertEquals("11000", root(again).findViewWithTag<EditText>("ec_rated").text.toString())
        assertFalse(again.draft.isDirty)
    }

    @Test fun ratingHandlesCommaPrecisionInvalidAndUnset() {
        val activity = open()
        val field = root(activity).findViewWithTag<EditText>("ec_rated")
        val unit = root(activity).findViewWithTag<View>("ec_rated_unit")
        unit.performClick()
        field.setText("5,12345")
        assertEquals(5123.45, activity.draft.config.ratedPowerW, 0.0)
        unit.performClick()
        assertEquals("5123.45", field.text.toString())
        field.setText("")
        unit.performClick()
        assertFalse(activity.save())
        field.setText("0")
        assertEquals(View.GONE, root(activity).findViewWithTag<View>("ec_rated_fix").visibility)
        assertTrue(activity.save())
        assertEquals(0.0, saved().ratedPowerW, 0.0)
    }

    @Test fun powerLimitStillRejectsOnlyAboveTenRatingsAndExplainsUnits() {
        val def = EnergyConfig().catalog().single { it.id == EnergyRoles.HOUSE_POWER }
        val value = EnergyMeasure(227.0, quality = EnergyQuality.VALID)
        val rejected = EnergyTelemetry.checked(def, value, 11.0)
        assertEquals(EnergyQuality.INVALID, rejected.quality)
        assertTrue(rejected.reason.contains("110 Вт"))
        assertEquals(value, EnergyTelemetry.checked(def, value, 11000.0))
        assertEquals(value, EnergyTelemetry.checked(def, value, 22.7))
    }

    @Test fun nothingIsWrittenUntilSaveAndForeignKeysSurvive() {
        val activity = open()
        (root(activity).findViewWithTag<EditText>("ec_title")).setText("Энергия дома")
        (root(activity).findViewWithTag<EditText>("ec_reserve")).setText("25")
        activity.draft.update { it.copy(batteries = listOf(it.batteries[0].copy(capacityKwh = 15.0))) }
        assertTrue(activity.draft.isDirty)
        assertEquals("до «Сохранить» плитка прежняя", tile, manager.loadTiles().single { it.id == "ec" })
        assertTrue(activity.save())
        val after = manager.loadTiles().single { it.id == "ec" }
        assertEquals("Энергия дома", after.title)
        assertEquals(25.0, saved().battery.reservePct, 0.0)
        assertEquals(15.0, saved().capacityKwh, 0.0)
        assertEquals("keep", JSONObject(after.config).getString("custom"))
        assertEquals(tile.x to tile.y, after.x to after.y)
    }

    @Test fun homePeoplePickerSavesOnlyCheckedPersonEntities() {
        model.onStatesSnapshot(listOf(
            HaEntityState("person.anna", "home", JSONObject().put("friendly_name", "Анна")),
            HaEntityState("person.boris", "not_home", JSONObject().put("friendly_name", "Борис")),
            HaEntityState("device_tracker.phone", "home", JSONObject().put("friendly_name", "Телефон"))
        ))
        val activity = open()
        val toggle = root(activity).findViewWithTag<androidx.appcompat.widget.SwitchCompat>("ec_home_presence")
        assertFalse(toggle.isChecked)
        toggle.isChecked = true
        root(activity).findViewWithTag<View>("ec_home_people").performClick()
        val picker = latest()
        val list = picker.listView
        assertEquals(2, list.count)
        list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0))
        assertTrue(list.isItemChecked(0))
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(listOf("person.anna"), activity.draft.config.display.homePersonIds)
        assertTrue(saved().display.homePersonIds.isEmpty())
        assertTrue(activity.save())
        assertTrue(saved().display.showPeopleAtHome)
        assertEquals(listOf("person.anna"), saved().display.homePersonIds)
    }

    @Test fun pickingSourcesAddsPrimaryAndBackupAndPreviewShowsValue() {
        val activity = open()
        val def = activity.draft.config.catalog().first { it.id == EnergyRoles.PV_POWER }
        activity.editRole(def)
        val dialog = latest()
        (dialog.view("ec_role_add") as android.widget.Button).performClick()
        val picker = checkNotNull(activity.kit.openPicker)
        (picker.window!!.decorView.findViewWithTag<EditText>("bm_pick_search")).setText("pv_total")
        val list = picker.window!!.decorView.findViewWithTag<ListView>("bm_pick_list")
        assertEquals(1, list.adapter.count)
        list.performItemClick(null, 0, 0); idle()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        assertEquals("sensor.pv_total", activity.draft.config.role(EnergyRoles.PV_POWER).sources.single().entityId)
        // Единица из HA (кВт) пересчитана: на предпросмотре 1,50 кВт, а не 1,5 Вт.
        assertTrue(activity.preview.labels.map { it.text }.toString(), "1,50 кВт" in activity.preview.labels.map { it.text })
        val button = root(activity).findViewWithTag<TextView>("ec_role_${EnergyRoles.PV_POWER}")
        assertTrue(button.text.toString(), button.text.contains("Солнце всего") && button.text.contains("1,50 кВт"))
    }

    @Test fun importTakesBindingsFromOldTilesAndCancelDiscardsThem() {
        val activity = open()
        root(activity).findViewWithTag<View>("ec_import").performClick(); idle()
        assertEquals("11000", root(activity).findViewWithTag<EditText>("ec_rated").text.toString())
        assertEquals(11000.0, activity.draft.config.ratedPowerW, 0.0)
        assertEquals("sensor.grid_voltage", activity.draft.config.role(EnergyRoles.GRID_VOLTAGE).sources.single().entityId)
        assertEquals("сеть 228 В на предпросмотре", EnergyState.GridStatus.PRESENT, activity.preview.boundState!!.grid.status)
        activity.leave(); idle()
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); idle()   // «Не сохранять»
        assertTrue(saved().role(EnergyRoles.GRID_VOLTAGE).sources.isEmpty())
        assertEquals(tile, manager.loadTiles().single { it.id == "ec" })
    }

    @Test fun demoSwitchAndTopologyChangeRebuildRolesWithoutLosingDraft() {
        val activity = open()
        root(activity).findViewWithTag<androidx.appcompat.widget.SwitchCompat>("ec_demo").isChecked = true; idle()
        assertTrue(activity.preview.boundState!!.demo)
        assertTrue("ДЕМО" in activity.preview.labels.map { it.text })
        root(activity).findViewWithTag<androidx.appcompat.widget.SwitchCompat>("ec_demo").isChecked = false; idle()
        assertFalse(activity.preview.boundState!!.demo)
        activity.draft.update { it.copy(mpptCount = 4, gridPhases = 3) }
        activity.rebuildRoles(); idle()
        assertNotNull(root(activity).findViewWithTag<View>("ec_role_pv4_power"))
        assertNotNull(root(activity).findViewWithTag<View>("ec_role_grid_voltage_l3"))
        // Поворот: черновик восстанавливается.
        val state = android.os.Bundle()
        val controller = Robolectric.buildActivity(EnergyCenterEditorActivity::class.java, Intent(context, EnergyCenterEditorActivity::class.java).putExtra("tile_id", "ec"))
        controller.create().get().draft.update { it.copy(mpptCount = 5, inverterModel = "11 кВт") }
        root(controller.get()).findViewWithTag<EditText>("ec_rated").setText("11000")
        controller.saveInstanceState(state)
        val again = Robolectric.buildActivity(EnergyCenterEditorActivity::class.java, Intent(context, EnergyCenterEditorActivity::class.java).putExtra("tile_id", "ec")).create(state).get()
        assertEquals("11000", root(again).findViewWithTag<EditText>("ec_rated").text.toString())
        assertEquals(11000.0, again.draft.config.ratedPowerW, 0.0)
        assertEquals(5, again.draft.config.mpptCount)
        assertEquals("11 кВт", again.draft.config.inverterModel)
    }

    @Test fun controlsRulesAndAlertsAreEditedInDraftOnly() {
        val activity = open()
        EnergyEditorDialogs.controls(activity); idle()
        (latest().view("ec_control_add") as android.widget.Button).performClick(); idle()
        val control = latest()
        (control.view("ec_control_label") as EditText).setText("Приоритет")
        (control.view("ec_control_pick") as android.widget.Button).performClick()
        val picker = checkNotNull(activity.kit.openPicker)
        val list = picker.window!!.decorView.findViewWithTag<ListView>("bm_pick_list")
        assertEquals("в выборе только сущности, которыми панель умеет управлять", 1, list.adapter.count)
        list.performItemClick(null, 0, 0); idle()
        control.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        val added = activity.draft.config.controls.single()
        assertEquals("select.priority", added.entityId)
        assertEquals("новая функция защищена подтверждением и PIN", EnergyPolicy.PIN, added.policy)

        EnergyEditorDialogs.rules(activity); idle()
        (latest().view("ec_rule_add") as android.widget.Button).performClick(); idle()
        val rule = latest()
        (rule.view("ec_rule_name") as EditText).setText("Ночной заряд")
        (rule.view("ec_rule_control") as android.widget.Spinner).setSelection(1)
        (rule.view("ec_rule_value") as EditText).setText("UTI")
        (rule.view("ec_rule_from") as EditText).setText("23:00")
        (rule.view("ec_rule_to") as EditText).setText("06:30")
        val yaml = rule.view("ec_rule_yaml") as android.widget.Button
        assertFalse("YAML из редактора недоступен", yaml.isEnabled)
        yaml.performClick(); idle()
        assertSame(rule, latest())
        assertFalse(rule.view("ec_rule_armed").isEnabled)
        rule.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        val made = activity.draft.config.rules.single()
        assertEquals(23 * 60 to 6 * 60 + 30, made.fromMinute to made.toMinute)
        assertFalse("новое правило не разрешено, пока владелец не включит", made.armed)
        assertEquals(EnergyConfig.SmartMode.OBSERVE, activity.draft.config.smart.mode)

        EnergyEditorDialogs.alerts(activity); idle()
        val alerts = latest()
        ((alerts.view("ec_alert_list") as LinearLayout).findViewWithTag<View>("ec_alert_soc_critical")).performClick(); idle()
        val one = latest()
        (one.view("ec_alert_threshold") as EditText).setText("15")
        (one.view("ec_alert_push") as androidx.appcompat.widget.SwitchCompat).isChecked = true
        one.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        (alerts.view("ec_push_service") as EditText).setText("notify.mobile_app_phone")
        alerts.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        val saved = activity.draft.config.alerts
        assertEquals(15.0, saved.rule(EnergyEvent.SOC_CRITICAL).threshold!!, 0.0)
        assertTrue(saved.rule(EnergyEvent.SOC_CRITICAL).sendToPhone)
        assertEquals("notify.mobile_app_phone", saved.pushService)
        assertEquals("в плитку ничего не записано", tile, manager.loadTiles().single { it.id == "ec" })
    }

    @Test fun invalidDraftIsNotSaved() {
        val activity = open()
        activity.draft.update { it.copy(battery = it.battery.copy(reservePct = 90.0, targetPct = 50.0)) }
        assertFalse(activity.save())
        assertEquals(tile, manager.loadTiles().single { it.id == "ec" })
    }
}
