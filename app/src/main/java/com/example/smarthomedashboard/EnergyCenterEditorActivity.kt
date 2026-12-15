package com.example.smarthomedashboard

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import com.example.smarthomedashboard.data.TileManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Редактор плитки «Энергоцентр» (docs/energy-center.md, «Редактор»): слева — предпросмотр (живые данные панели или
 * демонстрация), справа — состав системы, датчики по ролям (основной и резервные источники), пороги и вид.
 * Данные — только уже полученные ViewModel панели; до «Сохранить» ничего не записывается, команд в HA нет вовсе.
 */
class EnergyCenterEditorActivity : PinProtectedActivity() {
    private lateinit var tileManager: TileManager
    internal lateinit var draft: EnergyDraft
        private set
    internal lateinit var preview: EnergyFlowView
        private set
    private var model = MainUiState()
    private var previewJob: Job? = null
    internal val kit = ModernEditorKit(this) { model }
    /** Единица сущности в HA (для текста автоматизации); null — неизвестна. */
    internal fun unitOf(id: String): String? = model.entityAttributes[id]?.optString("unit_of_measurement")?.takeIf { it.isNotBlank() }
    private val memory = EnergyMemory()
    private val demoMemory = EnergyMemory()
    /** Числовые поля, где сейчас не число (подписи полей). */
    private val badNumbers = LinkedHashSet<String>()
    private var ratedInKw = false
    private lateinit var rolesBox: LinearLayout
    private lateinit var batteriesBox: LinearLayout
    private lateinit var previewNote: TextView
    private var demoStartedAt = SystemClock.elapsedRealtime()
    private val demoTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (draft.config.demo.enabled) render()
            preview.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tileManager = TileManager(this)
        val tile = intent.getStringExtra("tile_id")?.let { id -> tileManager.loadTiles().find { it.id == id } }
        if (tile == null || tile.type != EnergyConfig.TYPE) {
            Toast.makeText(this, "Плитка не найдена", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        draft = savedInstanceState?.getString(STATE_DRAFT)?.let {
            try { EnergyDraft.restore(it, tile) } catch (_: Exception) { null }
        } ?: EnergyDraft(tile)
        TileEditorPreviewSource.states?.value?.let { model = it }
        ratedInKw = savedInstanceState?.getBoolean(STATE_KW) ?: (draft.config.ratedPowerW >= 1000)
        buildUi()
        render()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leave()
        })
        kit.loadCachedEntities()
    }

    // ---- Экран ----

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(12), kit.dp(16), 0)
        }
        root.addView(ModernUi.topBar(this, "Энергоцентр") { leave() })
        if (draft.config.readOnly) root.addView(kit.label("Эта плитка настроена более новой версией приложения: менять её здесь нельзя, чтобы ничего не потерять.", 15f)
            .apply { setTextColor(EnergyFlowView.AMBER); tag = "ec_readonly" })
        root.addView(kit.hintBar(UserHints.Hint.ENERGY_CENTER_EDITOR,
            "Справа выберите датчики Home Assistant для каждой величины: первый источник — основной, остальные — резервные. " +
                "Чего нет — оставьте пустым: на плитке будет прочерк, а не ноль. Кнопка «Взять датчики из других плиток» перенесёт " +
                "то, что уже выбрано в плитках «Инвертор», «АКБ» и «Электропитание». Изменения применяются только кнопкой «Сохранить»."))

        val landscape = resources.configuration.screenWidthDp >= resources.configuration.screenHeightDp
        val body = LinearLayout(this).apply { orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        preview = EnergyFlowView(this).apply { tag = "ec_editor_preview" }
        // Предпросмотр 16:9; касание узла открывает его датчики.
        val frame = object : FrameLayout(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val width = MeasureSpec.getSize(widthSpec)
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec((width * 9f / 16f).toInt(), MeasureSpec.EXACTLY))
            }
        }
        frame.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        preview.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                view.performClick()
                preview.zoneAt(event.x, event.y)?.let(::openZone)
            }
            true
        }
        left.addView(frame)
        previewNote = kit.label("", 14f).apply { tag = "ec_preview_note" }
        left.addView(previewNote)
        left.addView(demoControls())
        // На альбомном экране предпросмотр с подписями может не поместиться по высоте — левая колонка прокручивается.
        body.addView(if (landscape) ScrollView(this).apply { tag = "ec_left_scroll"; addView(left) } else left,
            if (landscape) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.45f)
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(8), 0, kit.dp(8), kit.dp(12))
        }
        buildSide(side)
        body.addView(ModernUi.sideCard(this, ScrollView(this).apply { tag = "ec_side_scroll"; addView(side) }),
            if (landscape) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = kit.dp(16) }
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = kit.dp(12) })
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(kit.footer("ec", { leave() }, { save() }))
        setContentView(root)
        preview.postDelayed(demoTick, 1_000L)
    }

    private fun demoControls(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(ModernUi.plainSwitch(this).apply {
            tag = "ec_demo"
            text = "Демонстрация вместо данных дома"
            isChecked = draft.config.demo.enabled
            setOnCheckedChangeListener { _, checked ->
                draft.update { it.copy(demo = it.demo.copy(enabled = checked)) }
                demoStartedAt = SystemClock.elapsedRealtime(); demoMemory.reset()
                render()
            }
        })
        val items = EnergyDemo.scenarios
        box.addView(ModernUi.spinner(this).apply {
            tag = "ec_demo_scenario"
            adapter = kit.whiteAdapter(items.map { "${it.id} · ${it.title}" })
            setSelection(items.indexOfFirst { it.id == draft.config.demo.scenario }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val picked = items[position].id
                    if (picked == draft.config.demo.scenario) return
                    draft.update { it.copy(demo = it.demo.copy(scenario = picked)) }
                    demoStartedAt = SystemClock.elapsedRealtime(); demoMemory.reset()
                    render()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        })
        box.addView(kit.label("В демонстрации плитка показывает выдуманные числа с пометкой «ДЕМО»: в Home Assistant ничего не отправляется, " +
            "история, оповещения и автоматика не работают. Сохранённая с включённой демонстрацией плитка так и будет показывать её.", 13f))
        return box
    }

    private fun buildSide(side: LinearLayout) {
        fun section(title: String) = side.addView(kit.label(title, 18f, bold = true).apply { setPadding(0, kit.dp(14), 0, kit.dp(2)) })
        fun text(label: String, tag: String, value: String, hint: String, onChange: (String) -> Unit) {
            side.addView(kit.label(label, 14f))
            side.addView(kit.input(value, hint).apply { this.tag = tag; addTextChangedListener(kit.watcher { onChange(it.trim()); render() }) })
        }
        fun number(label: String, tag: String, value: Double, hint: String, onChange: (Double) -> Unit) {
            side.addView(kit.label(label, 14f))
            side.addView(kit.input(plain(value), hint).apply {
                this.tag = tag
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                // Пустое или нечисловое поле не меняет черновик, но и сохранить не даёт: иначе ушло бы прежнее значение, а поле
                // выглядело бы пустым.
                addTextChangedListener(kit.watcher { text ->
                    val value = BatteryFormat.number(text)?.takeIf { it.isFinite() }
                    if (value == null) badNumbers.add(label) else { badNumbers.remove(label); onChange(value); render() }
                })
            })
        }
        fun choice(label: String, tag: String, titles: List<String>, selected: Int, onPick: (Int) -> Unit) {
            side.addView(kit.label(label, 14f))
            side.addView(ModernUi.spinner(this).apply {
                this.tag = tag
                adapter = kit.whiteAdapter(titles)
                setSelection(selected.coerceIn(0, titles.lastIndex))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    private var first = true
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        if (first) { first = false; if (position == selected) return }
                        onPick(position); render()
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            })
        }
        fun toggle(label: String, tag: String, value: Boolean, onChange: (Boolean) -> Unit) = side.addView(ModernUi.plainSwitch(this).apply {
            this.tag = tag
            text = label
            isChecked = value
            setOnCheckedChangeListener { _, checked -> onChange(checked); render() }
        })
        val c = draft.config

        section("Название")
        text("Название плитки", "ec_title", draft.title, "Энергоцентр") { draft.setTitle(it) }
        text("Надпись на инверторе", "ec_inv_name", c.inverterName, "Инвертор") { v -> draft.update { it.copy(inverterName = v.ifBlank { "Инвертор" }) } }
        text("Модель или номинал (мелко, необязательно)", "ec_inv_model", c.inverterModel, "например, 11 кВт") { v -> draft.update { it.copy(inverterModel = v) } }
        val refreshRating = ratedPowerField(side)

        section("Состав системы")
        choice("Входов солнечных панелей (MPPT)", "ec_mppt", (0..EnergyConfig.MAX_MPPT).map { if (it == 0) "нет" else it.toString() }, c.mpptCount) { n ->
            draft.update { it.copy(mpptCount = n) }; rebuildRoles()
        }
        choice("Внешняя сеть", "ec_phases", listOf("Одна фаза", "Три фазы"), if (c.gridPhases == 3) 1 else 0) { i ->
            draft.update { it.copy(gridPhases = if (i == 1) 3 else 1) }; rebuildRoles()
        }
        side.addView(kit.label("Аккумуляторы", 14f))
        batteriesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "ec_batteries" }
        side.addView(batteriesBox)
        side.addView(kit.button("+ Добавить АКБ", "ec_battery_add") {
            if (draft.config.batteries.size >= EnergyConfig.MAX_BATTERIES) return@button
            val n = draft.config.batteries.size + 1
            draft.update { it.copy(batteries = it.batteries + EnergyConfig.Battery("b${System.nanoTime().toString(36)}", "АКБ $n", it.batteries.first().chemistry, 0.0)) }
            rebuildBatteries(); rebuildRoles(); render()
        })
        side.addView(kit.label("Несколько АКБ считаются независимыми блоками: общий заряд — по ёмкости каждого. Если у вас одна общая BMS, оставьте одну АКБ.", 13f))
        text("Имя энергосистемы (одинаковое у плиток одной системы)", "ec_system", c.systemId, EnergyConfig.DEFAULT_SYSTEM) { v -> draft.update { it.copy(systemId = v) } }

        section("Датчики")
        side.addView(kit.button("Взять датчики из других плиток", "ec_import") {
            val before = draft.config.ratedPowerW
            importFromTiles()
            if (draft.config.ratedPowerW != before) refreshRating()
        })
        rolesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "ec_roles" }
        side.addView(rolesBox)

        section("АКБ: расчёт")
        number("Резерв, % (ниже него энергия не считается доступной)", "ec_reserve", c.battery.reservePct, "30") { v -> draft.update { it.copy(battery = it.battery.copy(reservePct = v)) } }
        number("Цель заряда, %", "ec_target", c.battery.targetPct, "100") { v -> draft.update { it.copy(battery = it.battery.copy(targetPct = v)) } }
        number("КПД заряда, %", "ec_eta_ch", c.battery.etaCharge * 100, "100") { v -> draft.update { it.copy(battery = it.battery.copy(etaCharge = v / 100)) } }
        number("КПД разряда, %", "ec_eta_dis", c.battery.etaDischarge * 100, "100") { v -> draft.update { it.copy(battery = it.battery.copy(etaDischarge = v / 100)) } }
        choice("Как считать остаток энергии", "ec_estimation", EnergyConfig.Estimation.entries.map { it.title }, c.battery.estimation.ordinal) { i ->
            draft.update { it.copy(battery = it.battery.copy(estimation = EnergyConfig.Estimation.entries[i])) }
        }
        number("Мощность меньше, Вт — «ожидание» (точки не бегут)", "ec_idle", c.battery.idleW, "15") { v -> draft.update { it.copy(battery = it.battery.copy(idleW = v.coerceAtLeast(0.0))) } }
        side.addView(kit.label("Резерв и цель — расчёт панели. В инвертор они не записываются.", 13f))

        section("Внешняя сеть: пороги")
        val g = c.grid
        number("Номинальное напряжение, В", "ec_g_nominal", g.nominalV, "230") { v -> draft.update { it.copy(grid = it.grid.copy(nominalV = v)) } }
        number("Ниже, В — сети нет", "ec_g_absent", g.absentBelowV, "90") { v -> draft.update { it.copy(grid = it.grid.copy(absentBelowV = v)) } }
        number("Низкое: авария, В", "ec_g_lowcrit", g.lowCritV, "180") { v -> draft.update { it.copy(grid = it.grid.copy(lowCritV = v)) } }
        number("Низкое: предупреждение, В", "ec_g_lowwarn", g.lowWarnV, "200") { v -> draft.update { it.copy(grid = it.grid.copy(lowWarnV = v)) } }
        number("Высокое: предупреждение, В", "ec_g_highwarn", g.highWarnV, "245") { v -> draft.update { it.copy(grid = it.grid.copy(highWarnV = v)) } }
        number("Высокое: авария, В", "ec_g_highcrit", g.highCritV, "255") { v -> draft.update { it.copy(grid = it.grid.copy(highCritV = v)) } }
        number("Частота: предупреждение при отклонении, Гц", "ec_g_hzwarn", g.warnHz, "1") { v -> draft.update { it.copy(grid = it.grid.copy(warnHz = v)) } }
        number("Частота: авария при отклонении, Гц", "ec_g_hzcrit", g.critHz, "2.5") { v -> draft.update { it.copy(grid = it.grid.copy(critHz = v)) } }
        number("Возврат сети подтверждать, с", "ec_g_confirm", g.returnConfirmSec.toDouble(), "5") { v -> draft.update { it.copy(grid = it.grid.copy(returnConfirmSec = v.toInt().coerceIn(0, 3600))) } }
        number("Возврат на основной датчик через, с", "ec_g_recover", g.primaryRecoverSec.toDouble(), "30") { v -> draft.update { it.copy(grid = it.grid.copy(primaryRecoverSec = v.toInt().coerceIn(0, 3600))) } }

        section("Вид")
        choice("Движение на схеме", "ec_fps", EnergyConfig.Fps.entries.map { it.title }, c.display.fps.ordinal) { i ->
            draft.update { it.copy(display = it.display.copy(fps = EnergyConfig.Fps.entries[i])) }
        }
        side.addView(kit.label("«Авто»: 30 кадров/с, во время разговора по домофону и в облегчённом режиме — 15, при перегреве планшета картинка замирает. Камеры и звонок важнее.", 13f))
        toggle("Погода в блоке «Солнце»", "ec_weather", c.display.weather) { v -> draft.update { it.copy(display = it.display.copy(weather = v)) } }
        toggle("Простая фраза под статусом сети", "ec_hint", c.display.hint) { v -> draft.update { it.copy(display = it.display.copy(hint = v)) } }
        text("Подпись на АКБ (пусто — «АКБ · химия»)", "ec_bat_label", c.display.batteryLabel, "АКБ · LiFePO₄") { v -> draft.update { it.copy(display = it.display.copy(batteryLabel = v)) } }
        toggle("Показывать, кто дома", "ec_home_presence", c.display.showPeopleAtHome) { enabled ->
            draft.update { it.copy(display = it.display.copy(showPeopleAtHome = enabled)) }
        }
        val people = kit.button(homePeopleLabel(), "ec_home_people") { }
        people.setOnClickListener {
            chooseHomePeople { people.text = homePeopleLabel() }
        }
        side.addView(people)

        section("Оповещения, управление, автоматика")
        side.addView(kit.button("Оповещения…", "ec_alerts") { EnergyEditorDialogs.alerts(this) })
        side.addView(kit.button("Управление через Home Assistant…", "ec_controls") { EnergyEditorDialogs.controls(this) })
        side.addView(kit.button("Автоматика и прогноз…", "ec_rules") { EnergyEditorDialogs.rules(this) })
        side.addView(kit.label("Управление и автоматика по умолчанию выключены. Панель ничего не отправляет в дом, пока вы сами не назначите функцию и не разрешите её.", 13f))
        side.addView(kit.button("Тип, размер, удаление плитки…", "ec_tile_settings") { openTileSettings() })
        rebuildBatteries()
        rebuildRoles()
    }

    /** Единица относится только к редактору. В черновике и конфигурации всегда ватты. */
    private fun ratedPowerField(side: LinearLayout): () -> Unit {
        val label = "Номинальная мощность инвертора"
        fun display(watts: Double, kw: Boolean = ratedInKw) = java.math.BigDecimal.valueOf(watts)
            .movePointLeft(if (kw) 3 else 0).stripTrailingZeros().toPlainString()
        val field = kit.input(display(draft.config.ratedPowerW), "0").apply {
            tag = "ec_rated"
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789.,")
            setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        }
        val note = kit.label("", 13f).apply { tag = "ec_rated_note" }
        val normalColor = note.textColors
        val unit = ModernUi.secondaryButton(this, "") {}.apply { tag = "ec_rated_unit" }
        fun refreshUnit() {
            val symbol = if (ratedInKw) "кВт" else "Вт"
            unit.text = "$symbol ⇄"
            unit.contentDescription = "Единица мощности: $symbol. Нажмите для пересчёта"
            field.contentDescription = "$label, $symbol"
        }
        val fix = ModernUi.secondaryButton(this, "") {
            val watts = draft.config.ratedPowerW
            ratedInKw = true
            refreshUnit()
            field.setText(display(watts, kw = false))
            field.setSelection(field.length())
        }.apply { tag = "ec_rated_fix" }
        fun explain(watts: Double?) {
            val small = watts != null && watts > 0 && watts < 100
            note.setTextColor(normalColor)
            if (small || watts == null) note.setTextColor(EnergyFlowView.AMBER)
            note.text = when {
                watts == null -> "Введите число или 0, если номинал неизвестен"
                watts == 0.0 -> "0 — номинал не задан"
                small -> "Меньше 100 Вт. Проверьте единицы мощности."
                else -> "${display(watts, kw = true)} кВт = ${display(watts, kw = false)} Вт"
            }
            if (watts != null && small && !ratedInKw) {
                fix.text = "Исправить на ${display(watts)} кВт"
                fix.visibility = View.VISIBLE
            } else fix.visibility = View.GONE
        }
        field.addTextChangedListener(kit.watcher { text ->
            val watts = text.replace(',', '.').toBigDecimalOrNull()
                ?.movePointRight(if (ratedInKw) 3 else 0)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
            explain(watts)
            if (watts == null) badNumbers.add(label) else {
                badNumbers.remove(label)
                if (watts != draft.config.ratedPowerW) {
                    draft.update { it.copy(ratedPowerW = watts) }
                    render()
                }
            }
        })
        unit.setOnClickListener {
            ratedInKw = !ratedInKw
            refreshUnit()
            if (label !in badNumbers) {
                field.setText(display(draft.config.ratedPowerW))
                field.setSelection(field.length())
            }
        }
        refreshUnit()
        explain(draft.config.ratedPowerW)
        side.addView(kit.label(label, 14f))
        side.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(unit, LinearLayout.LayoutParams(kit.dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        side.addView(note)
        side.addView(fix)
        return { field.setText(display(draft.config.ratedPowerW)) }
    }

    private fun plain(value: Double) = BatteryFormat.decimal(value, if (value % 1.0 == 0.0) 0 else 2, java.util.Locale.ROOT).trimEnd('0').trimEnd('.')
        .let { if (value % 1.0 == 0.0) BatteryFormat.decimal(value, 0, java.util.Locale.ROOT) else it }

    private fun homePeopleLabel() = draft.config.display.homePersonIds.size.let { count ->
        if (count == 0) "Выбрать людей из Home Assistant…" else "Люди для блока «Дома» ($count)…"
    }

    private fun chooseHomePeople(onSaved: () -> Unit) {
        val selected = draft.config.display.homePersonIds
        val candidates = kit.entityChoices().filter { EnergyHomePresence.isPersonId(it.first) }.toMap()
        val ids = (candidates.keys + selected).distinct().sortedBy { candidates[it] ?: it }
        val dialog = AlertDialog.Builder(this).setTitle("Люди для блока «Дома»")
        if (ids.isEmpty()) {
            kit.show(dialog.setMessage("Подключитесь к Home Assistant и добавьте людей в разделе «Настройки → Люди».")
                .setPositiveButton("Закрыть", null).create())
            return
        }

        val checked = BooleanArray(ids.size) { ids[it] in selected }
        val labels = ids.map { id ->
            candidates[id]?.takeUnless { it == id }?.let { "$it · $id" } ?: id
        }.toTypedArray()
        kit.show(dialog.setMultiChoiceItems(labels, checked) { _, index, value -> checked[index] = value }
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Готово") { _, _ ->
                val chosenIds = ids.filterIndexed { index, _ -> checked[index] }
                draft.update { it.copy(display = it.display.copy(homePersonIds = chosenIds)) }
                onSaved()
            }.create())
    }

    private fun rebuildBatteries() {
        batteriesBox.removeAllViews()
        draft.config.batteries.forEachIndexed { index, battery ->
            val capacity = if (battery.capacityKwh > 0) EnergyText.kwh(battery.capacityKwh) else "ёмкость не задана"
            batteriesBox.addView(kit.button("${battery.name} · ${battery.chemistry.ifBlank { "химия не указана" }} · $capacity", "ec_battery_$index") { editBattery(index) })
        }
    }

    internal fun rebuildRoles() {
        rolesBox.removeAllViews()
        val config = draft.config
        val tele = telemetry()
        EnergyRoles.Node.entries.forEach { node ->
            val defs = config.catalog().filter { it.node == node }
            if (defs.isEmpty()) return@forEach
            rolesBox.addView(kit.label(node.title, 15f, bold = true).apply { tag = "ec_node_${node.name.lowercase()}"; setPadding(0, kit.dp(10), 0, 0) })
            defs.forEach { def ->
                val role = config.role(def.id)
                val measure = tele.of(def.id)
                val source = role.sources.firstOrNull()?.entityId
                val status = when {
                    !role.configured -> "не выбран"
                    role.sources.isEmpty() -> "вручную: ${EnergyText.value(def.kind, measure)}"
                    else -> kit.entityName(source.orEmpty()) + (if (role.sources.size > 1) " (+${role.sources.size - 1} резерв.)" else "") +
                        " · " + (if (measure.shown) EnergyText.value(def.kind, measure) else measure.reason.ifBlank { measure.quality.title })
                }
                rolesBox.addView(kit.button("${role.label.ifBlank { def.label }}\n$status", "ec_role_${def.id}") { editRole(def) }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    if (role.configured && !measure.shown && !draft.config.demo.enabled) setTextColor(EnergyFlowView.AMBER)
                })
            }
        }
    }

    private fun telemetry() = EnergyTelemetry.read(draft.config, EnergyInputs.from(model), EnergySourceMemory(), SystemClock.elapsedRealtime())

    /** Предпросмотр: живые данные панели (без выдержек — сразу) или демонстрация. */
    internal fun render() {
        if (!::preview.isInitialized) return
        val config = draft.config
        preview.configure(config.display.fps, config.display.weather, config.display.hint)
        val now = SystemClock.elapsedRealtime()
        if (config.demo.enabled) {
            val scenario = EnergyDemo.scenario(config.demo.scenario)
            preview.bind(EnergyDemo.state(config, scenario, EnergyDemo.stepAt(scenario, (now - demoStartedAt) / 1_000L), demoMemory, now, System.currentTimeMillis()))
            previewNote.text = "Демонстрация: ${scenario.title}"
        } else {
            val inputs = EnergyInputs.from(model)
            val tele = EnergyTelemetry.read(config, inputs, memory.sources, now)
            preview.bind(EnergyModel.compute(config.copy(grid = config.grid.copy(returnConfirmSec = 0)), tele, memory, now, System.currentTimeMillis(), source = inputs))
            val configured = config.roles.values.count { it.configured }
            previewNote.text = if (configured == 0) "Датчики ещё не выбраны: на плитке прочерки. Нажмите на блок схемы или на строку справа."
                else "Предпросмотр по данным панели. Нажмите на блок схемы, чтобы открыть его датчики."
        }
    }

    // ---- Диалоги ----

    private fun openZone(zone: EnergyFlowView.Zone) {
        val node = when (zone) {
            EnergyFlowView.Zone.STATUS, EnergyFlowView.Zone.GRID -> EnergyRoles.Node.GRID
            EnergyFlowView.Zone.PV -> EnergyRoles.Node.PV
            EnergyFlowView.Zone.INVERTER -> EnergyRoles.Node.INVERTER
            EnergyFlowView.Zone.HOUSE -> EnergyRoles.Node.HOUSE
            EnergyFlowView.Zone.BATTERY -> EnergyRoles.Node.BATTERY
        }
        val defs = draft.config.catalog().filter { it.node == node }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: AlertDialog? = null
        defs.forEach { def ->
            val role = draft.config.role(def.id)
            list.addView(kit.button(def.label + if (role.configured) "  ✓" else "", "ec_zone_${def.id}") { dialog?.dismiss(); editRole(def) })
        }
        dialog = AlertDialog.Builder(this).setTitle(node.title).setView(ScrollView(this).apply { addView(kit.column(list)) })
            .setNegativeButton("Закрыть", null).create()
        kit.show(dialog)
    }

    /** Одна роль: источники (основной и резервные), единица, знак, подпись, ручное значение. */
    internal fun editRole(def: EnergyRoles.Def) {
        var role = draft.config.role(def.id)
        val sourcesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "ec_role_sources" }
        val labelInput = kit.input(role.label, def.label).apply { tag = "ec_role_label" }
        val manualInput = kit.input(role.manual?.let(::plain).orEmpty(), "пусто — не задано").apply {
            tag = "ec_role_manual"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        // Подтверждение свежести (docs/energy-center.md, «Свежесть показаний»): heartbeat, метка устройства, допустимый возраст.
        var heartbeat = role.fresh.heartbeat
        val heartbeatLabel = kit.label("", 14f).apply { tag = "ec_role_heartbeat" }
        fun showHeartbeat() { heartbeatLabel.text = if (heartbeat.isBlank()) "Heartbeat: не выбран" else "Heartbeat: ${kit.entityName(heartbeat)}\n$heartbeat" }
        showHeartbeat()
        val stampInput = kit.input(role.fresh.attribute, "атрибут с временем измерения (обычно пусто)").apply { tag = "ec_role_stamp" }
        val defaultAge = EnergyRoles.defaultMaxAgeSec(def)
        val ageInput = kit.input(if (role.fresh.maxAgeSec > 0) plain(role.fresh.maxAgeSec / 60.0) else "",
            if (defaultAge > 0) "по умолчанию ${defaultAge / 60} мин" else "по умолчанию без предела").apply {
            tag = "ec_role_max_age"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        fun redraw() {
            sourcesBox.removeAllViews()
            role.sources.forEachIndexed { index, source ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, kit.dp(6), 0, kit.dp(6)) }
                row.addView(kit.label((if (index == 0) "Основной: " else "Резервный $index: ") + kit.entityName(source.entityId) + "\n" + source.entityId +
                    (if (source.attribute.isNotBlank()) " · атрибут ${source.attribute}" else ""), 14f))
                val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                buttons.addView(kit.button("Заменить", "ec_source_pick_$index") {
                    kit.pickEntity(source.entityId) { picked -> role = role.copy(sources = role.sources.toMutableList().also { it[index] = source.copy(entityId = picked) }); redraw() }
                })
                if (index > 0) buttons.addView(kit.button("▲", "ec_source_up_$index") {
                    role = role.copy(sources = role.sources.toMutableList().also { val s = it.removeAt(index); it.add(index - 1, s) }); redraw()
                })
                buttons.addView(kit.button("Убрать", "ec_source_remove_$index") {
                    role = role.copy(sources = role.sources.filterIndexed { i, _ -> i != index }); redraw()
                })
                row.addView(buttons)
                if (def.kind != EnergyRoles.Kind.TEXT) {
                    row.addView(ModernUi.plainSwitch(this).apply {
                        tag = "ec_source_invert_$index"
                        text = if (def.kind == EnergyRoles.Kind.BINARY) "Наоборот: «выкл» у датчика — это «да»" else "Обратный знак"
                        isChecked = source.invert
                        setOnCheckedChangeListener { _, checked -> role = role.copy(sources = role.sources.toMutableList().also { it[index] = it[index].copy(invert = checked) }) }
                    })
                }
                val more = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                more.addView(kit.input(source.unit, "единица (пусто — из HA)").apply {
                    tag = "ec_source_unit_$index"
                    addTextChangedListener(kit.watcher { text -> role = role.copy(sources = role.sources.toMutableList().also { it[index] = it[index].copy(unit = text.trim()) }) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                more.addView(kit.input(source.attribute, "атрибут (обычно пусто)").apply {
                    tag = "ec_source_attribute_$index"
                    addTextChangedListener(kit.watcher { text -> role = role.copy(sources = role.sources.toMutableList().also { it[index] = it[index].copy(attribute = text.trim()) }) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(more)
                sourcesBox.addView(row)
            }
            if (role.sources.isEmpty()) sourcesBox.addView(kit.label("Источник не выбран.", 14f))
        }
        redraw()
        val add = kit.button("+ Выбрать сущность HA", "ec_role_add") {
            kit.pickEntity("") { picked -> role = role.copy(sources = role.sources + EnergyConfig.Source(picked)); redraw() }
        }
        val content = kit.column(sourcesBox, add)
        content.addView(kit.label("Первый источник — основной. Если он перестанет отвечать, плитка возьмёт следующий и пометит его как резервный.", 13f))
        if (def.hint.isNotBlank()) content.addView(kit.label(def.hint, 13f))
        if (def.kind != EnergyRoles.Kind.TEXT && def.kind != EnergyRoles.Kind.BINARY) content.addView(kit.label("Нужная единица: ${def.kind.unit} (кВт, мВ, Вт·ч и т. п. пересчитываются сами).", 13f))
        if (def.manual) { content.addView(kit.label("Значение вручную (если датчика нет)", 14f)); content.addView(manualInput) }
        content.addView(kit.label("Своя подпись", 14f))
        content.addView(labelInput)
        if (def.kind != EnergyRoles.Kind.TEXT) {
            content.addView(kit.label("Подтверждение свежести", 14f))
            content.addView(kit.label("Если число долго не меняется, панель не может знать, живой ли датчик. Значение старше допустимого " +
                "показывается серым с пометкой «не подтверждено» и не идёт в историю, обучение и оповещения. Heartbeat — сущность, " +
                "которая обновляется, пока устройство на связи (например, «последнее обновление» инвертора).", 13f))
            content.addView(heartbeatLabel)
            val heartbeatButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            heartbeatButtons.addView(kit.button("Выбрать heartbeat", "ec_role_heartbeat_pick") { kit.pickEntity(heartbeat) { picked -> heartbeat = picked; showHeartbeat() } })
            heartbeatButtons.addView(kit.button("Убрать", "ec_role_heartbeat_clear") { heartbeat = ""; showHeartbeat() })
            content.addView(heartbeatButtons)
            content.addView(stampInput)
            content.addView(kit.label("Допустимый возраст, мин", 14f))
            content.addView(ageInput)
        }
        val dialog = AlertDialog.Builder(this).setTitle(def.label).setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                val manual = if (def.manual) BatteryFormat.number(manualInput.text.toString()) else null
                val ageSec = BatteryFormat.number(ageInput.text.toString())?.takeIf { it.isFinite() && it > 0 }?.let { (it * 60).toInt().coerceIn(60, 7 * 86_400) } ?: 0
                val fresh = EnergyConfig.Freshness(heartbeat.trim(), stampInput.text.toString().trim(), ageSec)
                val next = role.copy(label = labelInput.text.toString().trim(), manual = manual, sources = role.sources.filter { it.entityId.isNotBlank() }, fresh = fresh)
                draft.update { it.withRole(next) }
                rebuildRoles(); render()
            }
            .setNegativeButton("Отмена", null).create()
        kit.show(dialog)
    }

    private fun editBattery(index: Int) {
        val battery = draft.config.batteries.getOrNull(index) ?: return
        val name = kit.input(battery.name, "АКБ").apply { tag = "ec_bat_name" }
        val chemistry = kit.input(battery.chemistry, "LiFePO₄").apply { tag = "ec_bat_chemistry" }
        val capacity = kit.input(if (battery.capacityKwh > 0) plain(battery.capacityKwh) else "", "кВт·ч").apply {
            tag = "ec_bat_capacity"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val ah = kit.input("", "А·ч").apply { tag = "ec_bat_ah"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val volts = kit.input("", "номинальное напряжение, В").apply { tag = "ec_bat_nominal"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val cells = kit.label("", 14f).apply { tag = "ec_bat_cells" }
        var cellIds = battery.cells
        fun showCells() { cells.text = if (cellIds.isEmpty()) "Напряжения ячеек не выбраны" else "Ячеек выбрано: ${cellIds.size}" }
        showCells()
        val content = kit.column(kit.label("Название", 14f), name, kit.label("Химия (подпись)", 14f), chemistry,
            kit.label("Паспортная ёмкость, кВт·ч", 14f), capacity,
            kit.label("…или А·ч и номинальное напряжение (например, 280 и 51,2):", 13f), ah, volts,
            kit.label("Номинальное напряжение — из паспорта, а не то, что на клеммах сейчас.", 13f), cells,
            kit.button("+ Добавить ячейку (датчик напряжения)", "ec_bat_cell_add") { kit.pickEntity("") { picked -> cellIds = cellIds + picked; showCells() } },
            kit.button("Убрать последнюю ячейку", "ec_bat_cell_remove") { cellIds = cellIds.dropLast(1); showCells() })
        val builder = AlertDialog.Builder(this).setTitle(battery.name).setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                val fromAh = BatteryFormat.number(ah.text.toString())?.let { a -> BatteryFormat.number(volts.text.toString())?.let { v -> a * v / 1_000 } }
                val kwh = fromAh ?: BatteryFormat.number(capacity.text.toString()) ?: 0.0
                val next = battery.copy(name = name.text.toString().trim().ifBlank { battery.name }, chemistry = chemistry.text.toString().trim(),
                    capacityKwh = kwh.coerceIn(0.0, 100_000.0), cells = cellIds)
                draft.update { it.copy(batteries = it.batteries.toMutableList().also { list -> list[index] = next }) }
                rebuildBatteries(); render()
            }
            .setNegativeButton("Отмена", null)
        if (draft.config.batteries.size > 1) builder.setNeutralButton("Удалить") { _, _ ->
            draft.update { it.copy(batteries = it.batteries.filterIndexed { i, _ -> i != index }) }
            rebuildBatteries(); rebuildRoles(); render()
        }
        kit.show(builder.create())
    }

    private fun importFromTiles() {
        val result = EnergyImport.from(tileManager.loadTiles(), draft.config)
        if (result.taken == 0) {
            Toast.makeText(this, "В плитках «Инвертор», «АКБ» и «Электропитание» нет выбранных датчиков, которых здесь ещё нет", Toast.LENGTH_LONG).show()
            return
        }
        draft.update { result.config }
        rebuildRoles(); render()
        Toast.makeText(this, "Перенесено привязок: ${result.taken}. Проверьте их и нажмите «Сохранить».", Toast.LENGTH_LONG).show()
    }

    // ---- Жизненный цикл ----

    override fun onStart() {
        super.onStart()
        previewJob?.cancel()
        TileEditorPreviewSource.states?.let { flow ->
            previewJob = lifecycleScope.launch {
                flow.collect {
                    model = it
                    if (::preview.isInitialized && !draft.config.demo.enabled) render()
                }
            }
        }
    }

    override fun onStop() {
        previewJob?.cancel()
        previewJob = null
        super.onStop()
    }

    override fun onDestroy() {
        if (::preview.isInitialized) preview.removeCallbacks(demoTick)
        kit.dispose()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::draft.isInitialized) outState.putString(STATE_DRAFT, draft.saveState())
        outState.putBoolean(STATE_KW, ratedInKw)
        super.onSaveInstanceState(outState)
    }

    // ---- Сохранение / отмена ----

    internal fun save(): Boolean {
        if (!requireAdmin()) return false
        badNumbers.firstOrNull()?.let { Toast.makeText(this, "Введите число: «$it»", Toast.LENGTH_LONG).show(); return false }
        draft.validationError()?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show(); return false }
        val latest = tileManager.loadTiles().find { it.id == draft.original.id }
        if (latest == null || latest != draft.original) {
            Toast.makeText(this, "Плитка изменена другим экраном. Закройте редактор и откройте её заново.", Toast.LENGTH_LONG).show()
            return false
        }
        // Одна энергосистема — одни настройки (EC-AUD-033): у других плиток этой системы меняется всё, кроме вида и демонстрации.
        val saved = draft.applyTo(latest)
        val system = EnergyConfig.from(saved.config)
        var synced = 0
        val tiles = tileManager.loadTiles().map { tile ->
            if (tile.id == saved.id) return@map saved
            if (tile.type != EnergyConfig.TYPE || system.demo.enabled) return@map tile
            val other = EnergyConfig.from(tile.config)
            if (other.systemId != system.systemId || other.demo.enabled || other.readOnly || other.systemPart() == system.systemPart()) return@map tile
            synced++
            tile.copy(config = other.withSystemOf(system).writeTo(tile.config))
        }
        if (!tileManager.saveTiles(tiles)) {
            Toast.makeText(this, "Не удалось сохранить", Toast.LENGTH_LONG).show()
            return false
        }
        Toast.makeText(this, if (synced > 0) "Сохранено; настройки энергосистемы обновлены ещё в $synced плитк${if (synced == 1) "е" else "ах"}" else "Сохранено", Toast.LENGTH_SHORT).show()
        setResult(Activity.RESULT_OK)
        finish()
        return true
    }

    internal fun leave() {
        if (!::draft.isInitialized || !draft.isDirty) { finish(); return }
        kit.show(ModernUi.leaveDialog(this, "Настройки «${draft.title}» пока не записаны.", { save() }, { finish() }))
    }

    private fun openTileSettings() {
        if (draft.isDirty) {
            Toast.makeText(this, "Сначала сохраните или отмените изменения", Toast.LENGTH_LONG).show()
            return
        }
        startActivity(Intent(this, TileSettingsActivity::class.java).putExtra("tile_id", draft.original.id))
        setResult(Activity.RESULT_OK)
        finish()
    }

    internal fun input(value: String, hint: String): EditText = kit.input(value, hint)

    companion object {
        private const val STATE_KW = "energy_rated_kw"
        private const val STATE_DRAFT = "energy_center_draft"
    }
}
