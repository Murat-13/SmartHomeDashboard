package com.example.smarthomedashboard

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat

/**
 * Диалоги редактора «Энергоцентра»: оповещения, функции управления, автоматика. Меняют только черновик редактора;
 * в Home Assistant отсюда ничего не уходит. Автоматика и локальный исполнитель включаются здесь же — редактор открыт
 * под PIN (если он задан), и разрешение запоминается для того сервера HA, к которому панель подключена сейчас.
 */
internal object EnergyEditorDialogs {
    private fun switch(editor: EnergyCenterEditorActivity, label: String, tag: String, value: Boolean) = SwitchCompat(editor).apply {
        text = label; this.tag = tag; isChecked = value; setTextColor(Color.WHITE)
    }

    private fun number(editor: EnergyCenterEditorActivity, value: String, hint: String, tag: String, signed: Boolean = false) = editor.input(value, hint).apply {
        this.tag = tag
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or if (signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0
    }

    private fun spinner(editor: EnergyCenterEditorActivity, titles: List<String>, selected: Int, tag: String) = Spinner(editor).apply {
        this.tag = tag
        adapter = editor.kit.whiteAdapter(titles)
        setSelection(selected.coerceIn(0, (titles.size - 1).coerceAtLeast(0)))
    }

    private fun plain(value: Double?) = value?.let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }.orEmpty()

    // ---- Оповещения ----

    fun alerts(editor: EnergyCenterEditorActivity) {
        val kit = editor.kit
        val list = LinearLayout(editor).apply { orientation = LinearLayout.VERTICAL; tag = "ec_alert_list" }
        fun redraw() {
            list.removeAllViews()
            val alerts = editor.draft.config.alerts
            EnergyEvent.entries.forEach { event ->
                val rule = alerts.rule(event)
                val how = if (!rule.enabled) "выключено" else listOfNotNull("журнал", "звук".takeIf { rule.sound }, "голос".takeIf { rule.voice }, "телефон".takeIf { rule.push },
                    rule.threshold?.let { "порог ${plain(it)} ${event.unit}" }).joinToString(", ")
                list.addView(kit.button("${event.title}\n$how", "ec_alert_${event.key}") { alert(editor, event, ::redraw) }.apply { gravity = android.view.Gravity.START })
            }
        }
        redraw()
        val alerts = editor.draft.config.alerts
        val from = number(editor, alerts.quietFromHour.toString(), "23", "ec_quiet_from")
        val to = number(editor, alerts.quietToHour.toString(), "7", "ec_quiet_to")
        val push = editor.input(alerts.pushService, "notify.mobile_app_…").apply { tag = "ec_push_service" }
        val content = kit.column(
            kit.label("Событие видно на плитке и попадает в журнал сразу. Звук, голос и уведомление на телефон — по правилу события. " +
                "Громкость и общие тихие часы голоса — в Настройках, «Голосовые уведомления». Одно и то же событие у старых плиток и здесь звучит один раз.", 13f),
            kit.label("Тихие часы «Энергоцентра»: с (час) — до (час)", 14f), from, to,
            kit.label("В тихие часы звучит только то, чему разрешено «и ночью».", 13f),
            kit.label("Служба уведомлений на телефон (из Home Assistant)", 14f), push,
            kit.label("Пусто — на телефон ничего не отправляется.", 13f), list)
        kit.show(AlertDialog.Builder(editor).setTitle("Оповещения").setView(ScrollView(editor).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                editor.draft.update { c -> c.copy(alerts = c.alerts.copy(quietFromHour = from.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: c.alerts.quietFromHour,
                    quietToHour = to.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: c.alerts.quietToHour, pushService = push.text.toString().trim())) }
            }.create())
    }

    private fun alert(editor: EnergyCenterEditorActivity, event: EnergyEvent, done: () -> Unit) {
        val kit = editor.kit
        val rule = editor.draft.config.alerts.rule(event)
        val enabled = switch(editor, "Оповещать", "ec_alert_enabled", rule.enabled)
        val sound = switch(editor, "Сигнал", "ec_alert_sound", rule.sound)
        val voice = switch(editor, "Голос", "ec_alert_voice", rule.voice)
        val push = switch(editor, "На телефон (через Home Assistant)", "ec_alert_push", rule.push)
        val night = switch(editor, "Звучать и ночью (в тихие часы)", "ec_alert_night", rule.night)
        val threshold = number(editor, plain(rule.threshold), plain(event.threshold), "ec_alert_threshold")
        val delay = number(editor, rule.delaySec.toString(), "0", "ec_alert_delay")
        val repeat = number(editor, rule.repeatMin.toString(), "0", "ec_alert_repeat")
        val content = kit.column(enabled, sound, voice, push, night)
        if (event.threshold != null) { content.addView(kit.label("Порог, ${event.unit}", 14f)); content.addView(threshold) }
        content.addView(kit.label("Ждать перед звуком, с (на плитке видно сразу)", 14f)); content.addView(delay)
        content.addView(kit.label("Повторять, пока длится, каждые … мин (0 — один раз)", 14f)); content.addView(repeat)
        kit.show(AlertDialog.Builder(editor).setTitle(event.title).setView(ScrollView(editor).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                val next = EnergyAlertRule(enabled.isChecked, sound.isChecked, voice.isChecked, push.isChecked,
                    if (event.threshold != null) BatteryFormat.number(threshold.text.toString()) ?: event.threshold else null,
                    delay.text.toString().toIntOrNull()?.coerceIn(0, 3_600) ?: 0, repeat.text.toString().toIntOrNull()?.coerceIn(0, 1_440) ?: 0, night.isChecked)
                editor.draft.update { c -> c.copy(alerts = c.alerts.with(event, next)) }
                done()
            }.setNegativeButton("Отмена", null).create())
    }

    // ---- Управление ----

    fun controls(editor: EnergyCenterEditorActivity) {
        val kit = editor.kit
        val list = LinearLayout(editor).apply { orientation = LinearLayout.VERTICAL; tag = "ec_control_list" }
        fun redraw() {
            list.removeAllViews()
            val controls = editor.draft.config.controls
            if (controls.isEmpty()) list.addView(kit.label("Функций пока нет: панель ничем не управляет.", 14f))
            controls.forEach { control ->
                list.addView(kit.button("${control.label.ifBlank { control.kind.title }}\n${control.entityId.ifBlank { "сущность не выбрана" }} · ${control.policy.title.lowercase()}",
                    "ec_control_${control.id}") { control(editor, control, ::redraw) }.apply { gravity = android.view.Gravity.START })
            }
        }
        redraw()
        val content = kit.column(
            kit.label("Функция — это сущность Home Assistant, которой панель может отдать команду: выбор режима (select), число (number), выключатель, скрипт " +
                "или готовая автоматизация. Панель не знает ваш инвертор: что умеет сущность, она берёт из Home Assistant. Команда считается выполненной, " +
                "только когда Home Assistant покажет новое значение.", 13f),
            list,
            kit.button("+ Добавить функцию", "ec_control_add") {
                control(editor, EnergyControlConfig("c" + java.lang.Long.toString(System.nanoTime(), 36), EnergyControlConfig.Kind.PRIORITY, "", ""), ::redraw, isNew = true)
            })
        kit.show(AlertDialog.Builder(editor).setTitle("Управление через Home Assistant").setView(ScrollView(editor).apply { addView(content) })
            .setPositiveButton("Готово", null).create())
    }

    private fun control(editor: EnergyCenterEditorActivity, original: EnergyControlConfig, done: () -> Unit, isNew: Boolean = false) {
        val kit = editor.kit
        var entity = original.entityId
        var readback = original.readbackEntity
        val kinds = EnergyControlConfig.Kind.entries.filter { it != EnergyControlConfig.Kind.HA_AUTOMATION }
        val kind = spinner(editor, kinds.map { it.title }, kinds.indexOf(original.kind), "ec_control_kind")
        val label = editor.input(original.label, "как назвать на панели").apply { tag = "ec_control_label" }
        val entityText = kit.label("", 14f).apply { tag = "ec_control_entity" }
        val readbackText = kit.label("", 14f).apply { tag = "ec_control_readback" }
        fun show() {
            entityText.text = if (entity.isBlank()) "Сущность не выбрана" else "${kit.entityName(entity)}\n$entity"
            readbackText.text = if (readback.isBlank()) "Факт читается у той же сущности" else "Факт: ${kit.entityName(readback)}\n$readback"
        }
        show()
        val policies = EnergyPolicy.entries
        val policy = spinner(editor, policies.map { it.title }, policies.indexOf(original.policy), "ec_control_policy")
        val min = number(editor, plain(original.min), "как в HA", "ec_control_min", signed = true)
        val max = number(editor, plain(original.max), "как в HA", "ec_control_max", signed = true)
        val labels = editor.input(original.optionLabels.entries.joinToString("; ") { "${it.key}=${it.value}" }, "SBU=Солнце → АКБ → Сеть; UTI=Сеть первой").apply { tag = "ec_control_labels" }
        val timeout = number(editor, original.timeoutSec.toString(), "20", "ec_control_timeout")
        val content = kit.column(
            kit.label("Что это", 14f), kind, kit.label("Название", 14f), label, entityText,
            kit.button("Выбрать сущность управления", "ec_control_pick") {
                kit.pickEntityWhere(entity, { it.substringBefore('.') in EnergyControlConfig.DOMAINS }) { picked -> entity = picked; show() }
            },
            readbackText,
            kit.button("Выбрать отдельную сущность факта", "ec_control_pick_readback") { kit.pickEntity(readback) { picked -> readback = picked; show() } },
            kit.button("Факт — у той же сущности", "ec_control_readback_same") { readback = ""; show() },
            kit.label("Защита", 14f), policy,
            kit.label("Для важного (режим, ток, заряд от сети) оставьте «Подтверждение и PIN». «Запрещено» — кнопки нет и автоматика эту функцию не тронет.", 13f),
            kit.label("Для числа: наименьшее и наибольшее (уже, чем разрешает Home Assistant)", 14f), min, max,
            kit.label("Для выбора: понятные подписи вариантов (вариант=подпись; …)", 14f), labels,
            kit.label("Сколько ждать подтверждения, с", 14f), timeout)
        val builder = AlertDialog.Builder(editor).setTitle(if (isNew) "Новая функция" else original.label.ifBlank { original.kind.title })
            .setView(ScrollView(editor).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                val picked = kinds[kind.selectedItemPosition.coerceAtLeast(0)]
                val next = original.copy(kind = picked, label = label.text.toString().trim().ifBlank { picked.title }, entityId = entity.trim(), readbackEntity = readback.trim(),
                    policy = policies[policy.selectedItemPosition.coerceAtLeast(0)], min = BatteryFormat.number(min.text.toString()), max = BatteryFormat.number(max.text.toString()),
                    optionLabels = labels.text.toString().split(';').mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }
                        .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }.toMap(),
                    timeoutSec = timeout.text.toString().toIntOrNull()?.coerceIn(5, 600) ?: 20)
                // Другая сущность, факт, защита или пределы — другая функция: правила с ней разрешаются заново (EC-REV-007).
                val changed = !isNew && (next.kind != original.kind || next.entityId != original.entityId || next.readbackEntity != original.readbackEntity ||
                    next.policy != original.policy || next.min != original.min || next.max != original.max)
                editor.draft.update { c -> c.copy(controls = if (c.controls.any { it.id == next.id }) c.controls.map { if (it.id == next.id) next else it } else c.controls + next,
                    rules = if (changed) c.rules.map { if (it.controlId == next.id && it.armed) it.copy(armed = false, armedHash = "") else it } else c.rules) }
                done()
            }.setNegativeButton("Отмена", null)
        if (!isNew) builder.setNeutralButton("Удалить") { _, _ ->
            editor.draft.update { c -> c.copy(controls = c.controls.filterNot { it.id == original.id }, rules = c.rules.map { if (it.controlId == original.id) it.copy(armed = false, controlId = "") else it }) }
            done()
        }
        kit.show(builder.create())
    }

    // ---- Автоматика ----

    fun rules(editor: EnergyCenterEditorActivity) {
        val kit = editor.kit
        val smart = editor.draft.config.smart
        val writeBlock = EnergyWritePolicy.blockedReason
        val modes = EnergyConfig.SmartMode.entries.filter { writeBlock == null || it != EnergyConfig.SmartMode.AUTO }
        val mode = spinner(editor, modes.map { it.title }, modes.indexOf(smart.mode).coerceAtLeast(0), "ec_smart_mode")
        val executor = switch(editor, "Этот планшет выполняет локальные правила", "ec_smart_executor", writeBlock == null && smart.localExecutor)
            .apply { isEnabled = writeBlock == null }
        val morning = number(editor, smart.morningHour.toString(), "7", "ec_smart_morning")
        val day = number(editor, plain(smart.tariffDay.takeIf { it > 0 }), "0", "ec_smart_tariff_day")
        val night = number(editor, plain(smart.tariffNight.takeIf { it > 0 }), "0", "ec_smart_tariff_night")
        val list = LinearLayout(editor).apply { orientation = LinearLayout.VERTICAL; tag = "ec_rule_list" }
        fun redraw() {
            list.removeAllViews()
            val config = editor.draft.config
            if (config.rules.isEmpty()) list.addView(kit.label("Правил пока нет.", 14f))
            config.rules.forEach { rule ->
                list.addView(kit.button("${rule.name.ifBlank { "Правило" }} · ${if (rule.effectiveArmed) "разрешено" else "не разрешено"}\n" +
                    EnergyAutomation.describe(rule, config.controls.firstOrNull { it.id == rule.controlId }), "ec_rule_${rule.id}") { rule(editor, rule, ::redraw) }
                    .apply { gravity = android.view.Gravity.START })
            }
        }
        redraw()
        val content = kit.column(
            kit.label("Режим", 14f), mode,
            kit.label(writeBlock ?: "«Наблюдение» — панель только считает. «Рекомендации» — ещё и советует. «Автоматически» — выполняет разрешённые правила сама. " +
                "По умолчанию — наблюдение.", 13f),
            executor,
            kit.label(if (writeBlock != null) "Серверные правила управляются в Home Assistant." else
                "Локальные правила работают, только пока этот планшет включён и на связи с Home Assistant; пропущенное время не догоняется. " +
                "Важное надёжнее отдать серверу: правило с исполнителем «Сервер Home Assistant». На втором планшете этот выключатель оставьте выключенным, " +
                "иначе команды уйдут дважды.", 13f),
            kit.label("Утро для прогноза «до утра», час", 14f), morning,
            kit.label("Тариф днём и ночью, руб/кВт·ч (0 — не учитывать)", 14f), day, night,
            kit.label("Правила", 16f, bold = true), list,
            kit.button("+ Добавить правило", "ec_rule_add") {
                rule(editor, EnergyRuleConfig("r" + java.lang.Long.toString(System.nanoTime(), 36), ""), ::redraw, isNew = true)
            })
        kit.show(AlertDialog.Builder(editor).setTitle("Автоматика и прогноз").setView(ScrollView(editor).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                val picked = modes[mode.selectedItemPosition.coerceAtLeast(0)]
                editor.draft.update { c ->
                    c.copy(smart = c.smart.copy(mode = picked, localExecutor = writeBlock == null && executor.isChecked,
                        // Разрешение действует для сервера HA, к которому панель подключена сейчас; на другом сервере автоматика молчит.
                        armedInstance = if (picked == EnergyConfig.SmartMode.AUTO) EnergyHub.currentInstance.orEmpty() else c.smart.armedInstance,
                        armedDevice = if (picked == EnergyConfig.SmartMode.AUTO) EnergyHub.deviceId(editor) else c.smart.armedDevice,
                        morningHour = morning.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: c.smart.morningHour,
                        tariffDay = BatteryFormat.number(day.text.toString())?.coerceAtLeast(0.0) ?: 0.0,
                        tariffNight = BatteryFormat.number(night.text.toString())?.coerceAtLeast(0.0) ?: 0.0))
                }
                if (picked == EnergyConfig.SmartMode.AUTO && EnergyHub.currentInstance == null)
                    android.widget.Toast.makeText(editor, "Панель ещё не подключена к Home Assistant: автоматика заработает после сохранения при подключённой панели", android.widget.Toast.LENGTH_LONG).show()
            }.create())
    }

    private fun minutes(text: String): Int? {
        val parts = text.trim().split(':', '.', ' ')
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return if (h in 0..23 && m in 0..59) h * 60 + m else null
    }

    private fun rule(editor: EnergyCenterEditorActivity, original: EnergyRuleConfig, done: () -> Unit, isNew: Boolean = false) {
        val kit = editor.kit
        val config = editor.draft.config
        val writeBlock = EnergyWritePolicy.blockedReason
        var automation = original.haAutomation
        val name = editor.input(original.name, "например, «Ночной заряд»").apply { tag = "ec_rule_name" }
        val executors = EnergyRuleConfig.Executor.entries
        val executor = spinner(editor, executors.map { it.title }, executors.indexOf(original.executor), "ec_rule_executor")
        val automationText = kit.label("", 14f).apply { tag = "ec_rule_automation" }
        fun show() { automationText.text = if (automation.isBlank()) "Автоматизация Home Assistant не выбрана" else "${kit.entityName(automation)}\n$automation" }
        show()
        val controls = config.controls
        val control = spinner(editor, listOf("— не выбрана —") + controls.map { it.label.ifBlank { it.kind.title } }, controls.indexOfFirst { it.id == original.controlId } + 1, "ec_rule_control")
        val value = editor.input(original.value, "вариант, число или on/off").apply { tag = "ec_rule_value" }
        val from = editor.input(EnergyAutomation.clock(original.fromMinute), "00:00").apply { tag = "ec_rule_from" }
        val to = editor.input(EnergyAutomation.clock(original.toMinute), "00:00").apply { tag = "ec_rule_to" }
        val days = EnergyAutomation.DAYS.mapIndexed { i, title -> switch(editor, title, "ec_rule_day_$i", original.days and (1 shl i) != 0) }
        val daysRow = LinearLayout(editor).apply { orientation = LinearLayout.HORIZONTAL; days.forEach { addView(it) } }
        val subjects = listOf("") + EnergyRuleConfig.SUBJECTS.keys
        val first = original.conditions.firstOrNull()
        val subject = spinner(editor, listOf("— без условия —") + EnergyRuleConfig.SUBJECTS.values, subjects.indexOf(first?.what.orEmpty()).coerceAtLeast(0), "ec_rule_subject")
        val below = spinner(editor, listOf("меньше", "больше"), if (first?.below == false) 1 else 0, "ec_rule_below")
        val threshold = number(editor, plain(first?.value), "значение", "ec_rule_threshold")
        val cooldown = number(editor, original.cooldownMin.toString(), "30", "ec_rule_cooldown")
        val armed = switch(editor, "Разрешить правило", "ec_rule_armed", writeBlock == null && original.effectiveArmed).apply { isEnabled = writeBlock == null }
        var armedTouched = false
        armed.setOnCheckedChangeListener { _, _ -> armedTouched = true }
        // Остальные условия редактор не показывает, но и не теряет (EC-AUD-008).
        val extra = original.conditions.drop(1)
        /** Правило из полей; ошибка ввода — не «весь день» и не «без условия», а отказ сохранить (EC-AUD-008). */
        fun build(): Pair<EnergyRuleConfig?, String?> {
            val what = subjects[subject.selectedItemPosition.coerceAtLeast(0)]
            val number = BatteryFormat.number(threshold.text.toString())
            val fromMin = minutes(from.text.toString()) ?: return null to "Неверное время «с»: нужно ЧЧ:ММ"
            val toMin = minutes(to.text.toString()) ?: return null to "Неверное время «до»: нужно ЧЧ:ММ"
            if (what.isNotEmpty() && (number == null || !number.isFinite())) return null to "Порог условия — не число"
            val conditions = (if (what.isNotEmpty()) listOf(EnergyRuleConfig.Condition(what, below.selectedItemPosition == 0, number!!)) else emptyList()) + extra
            val next = original.copy(name = name.text.toString().trim().ifBlank { "Правило" }, executor = executors[executor.selectedItemPosition.coerceAtLeast(0)],
                haAutomation = automation.trim(), controlId = controls.getOrNull(control.selectedItemPosition - 1)?.id.orEmpty(), value = value.text.toString().trim(),
                fromMinute = fromMin, toMinute = toMin,
                days = days.foldIndexed(0) { i, mask, view -> if (view.isChecked) mask or (1 shl i) else mask },
                conditions = conditions, damaged = "",
                cooldownMin = cooldown.text.toString().toIntOrNull()?.coerceIn(1, 1_440) ?: 30)
            // Разрешение — версии правила: изменили смысл и не разрешили заново — правило выключено (EC-AUD-008).
            val keep = writeBlock == null && armed.isChecked && (armedTouched || next.semanticHash() == original.semanticHash())
            if (keep) next.problem(config)?.let { return null to "Разрешить нельзя: $it" }
            return (if (keep) next.armedNow() else next.copy(armed = false, armedHash = "")) to null
        }
        val content = kit.column(
            kit.label("Название", 14f), name, kit.label("Кто выполняет", 14f), executor,
            kit.label(if (writeBlock != null) "Сервер: привязка для просмотра состояния готовой автоматизации Home Assistant." else
                "Сервер: панель только включает и выключает готовую автоматизацию Home Assistant — она работает и при выключенном планшете. " +
                "Планшет: правило выполняет эта панель.", 13f),
            automationText,
            kit.button("Выбрать автоматизацию Home Assistant", "ec_rule_pick_automation") {
                kit.pickEntityWhere(automation, { it.startsWith("automation.") }) { picked -> automation = picked; show() }
            },
            kit.label("Для правила планшета: что сделать", 14f), control, value,
            kit.label("Время: с — до (ЧЧ:ММ; одинаковое — весь день; через полночь можно)", 14f), from, to,
            kit.label("Дни недели (ничего не выбрано — каждый день)", 14f), daysRow,
            kit.label("Условие по живым данным", 14f), subject, below, threshold,
            kit.label(if (extra.isEmpty()) "" else "Ещё условий: ${extra.size} — сохраняются как были (здесь не редактируются).", 13f),
            kit.label("Пауза между срабатываниями, мин", 14f), cooldown, armed,
            kit.label(if (writeBlock != null) "Разрешение правил и экспорт YAML отключены в этой версии." else
                "Новое и перенесённое с другого планшета правило всегда выключено, пока вы его не разрешите.", 13f),
            kit.button("Текст автоматизации для Home Assistant (YAML)…", "ec_rule_yaml") {
                if (writeBlock != null) return@button
                val rule = build().first ?: return@button
                val compiled = EnergyYaml.compile(rule, editor.draft.config) { id -> editor.unitOf(id) }
                val text = compiled.text ?: run {
                    android.widget.Toast.makeText(editor, "Текст не составлен: ${compiled.refusal}", android.widget.Toast.LENGTH_LONG).show(); return@button
                }
                val view = TextView(editor).apply { this.text = text; setTextIsSelectable(true); setTextColor(Color.WHITE); typeface = android.graphics.Typeface.MONOSPACE; tag = "ec_rule_yaml_text"
                    val pad = kit.dp(16); setPadding(pad, pad, pad, pad) }
                kit.show(AlertDialog.Builder(editor).setTitle("Автоматизация для Home Assistant")
                    .setMessage("Панель не записывает автоматизации на сервер сама. Скопируйте текст в Home Assistant, проверьте сущности, затем выберите здесь созданную автоматизацию.")
                    .setView(ScrollView(editor).apply { addView(view) })
                    .setPositiveButton("Поделиться") { _, _ ->
                        try { editor.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Текст автоматизации")) }
                        catch (_: Exception) {}
                    }.setNegativeButton("Закрыть", null).create())
            }.apply { isEnabled = writeBlock == null })
        val builder = AlertDialog.Builder(editor).setTitle(if (isNew) "Новое правило" else original.name.ifBlank { "Правило" })
            .setView(ScrollView(editor).apply { addView(content) })
            .setPositiveButton("Готово") { _, _ ->
                val (next, error) = build()
                if (next == null) { android.widget.Toast.makeText(editor, "$error. Правило не изменено.", android.widget.Toast.LENGTH_LONG).show(); return@setPositiveButton }
                if (original.effectiveArmed && !next.effectiveArmed && writeBlock == null)
                    android.widget.Toast.makeText(editor, "Правило изменено — разрешите его заново", android.widget.Toast.LENGTH_LONG).show()
                editor.draft.update { c -> c.copy(rules = if (c.rules.any { it.id == next.id }) c.rules.map { if (it.id == next.id) next else it } else c.rules + next) }
                done()
            }.setNegativeButton("Отмена", null)
        if (!isNew) builder.setNeutralButton("Удалить") { _, _ -> editor.draft.update { c -> c.copy(rules = c.rules.filterNot { it.id == original.id }) }; done() }
        kit.show(builder.create())
    }
}
