package com.example.smarthomedashboard

import org.json.JSONArray
import org.json.JSONObject

/** События «Энергоцентра», о которых можно оповещать (docs/energy-center.md, «Оповещения»). */
internal enum class EnergyEvent(val key: String, val title: String, val critical: Boolean, val threshold: Double? = null,
                                val unit: String = "", val defaultOn: Boolean = true) {
    GRID_LOST("grid_lost", "Внешняя сеть пропала", true),
    GRID_BACK("grid_back", "Внешняя сеть вернулась", false),
    GRID_QUALITY("grid_quality", "Напряжение или частота сети вне нормы", false),
    SOC_LOW("soc_low", "Низкий заряд АКБ", false, 30.0, "%"),
    SOC_CRITICAL("soc_critical", "Критически низкий заряд АКБ", true, 10.0, "%"),
    OVERLOAD("overload", "Перегрузка инвертора", true, 90.0, "%"),
    INV_HOT("inv_hot", "Перегрев инвертора", true, 70.0, "°C"),
    BAT_HOT("bat_hot", "Перегрев АКБ", true, 50.0, "°C"),
    CELL_IMBALANCE("cell_imbalance", "Разбаланс ячеек", false, 100.0, "мВ", defaultOn = false),
    FAULT("fault", "Авария инвертора или защита BMS", true),
    DATA_LOST("data_lost", "Потеря данных", false, defaultOn = false),
    RESERVE_SHORT("reserve_short", "Резерва может не хватить до утра", false, defaultOn = false),
    SOURCE_SWITCH("source_switch", "Переход на резервный датчик или расхождение датчиков", false, defaultOn = false),
    HOUSE_DARK("house_dark", "Дом обесточен", true),
    AUTOMATION("automation", "Автоматика: ошибка действия", false);

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }
}

/** Как оповещать об одном событии. Визуальная отметка и журнал — всегда; звук, голос и телефон — по выбору. */
internal data class EnergyAlertRule(
    val enabled: Boolean,
    val sound: Boolean = true,
    val voice: Boolean = true,
    val push: Boolean = false,
    val threshold: Double? = null,
    /** Событие должно держаться столько секунд, прежде чем прозвучит (на картинке видно сразу). */
    val delaySec: Int = 0,
    /** Повтор, пока событие длится; 0 — один раз. */
    val repeatMin: Int = 0,
    /** Звучать в тихие часы. */
    val night: Boolean = false,
    val phoneEnabled: Boolean? = null,
    val phoneAtNight: Boolean? = null
) {
    val sendToPhone get() = phoneEnabled ?: (enabled && push)
    val sendToPhoneAtNight get() = phoneAtNight ?: night
}

internal data class EnergyAlertConfig(
    val rules: Map<EnergyEvent, EnergyAlertRule> = emptyMap(),
    val quietFromHour: Int = 23,
    val quietToHour: Int = 7,
    /** Служба HA для уведомления на телефон, например `notify.mobile_app_…`; пусто — не отправлять. */
    val pushService: String = ""
) {
    fun rule(event: EnergyEvent): EnergyAlertRule = rules[event]
        ?: EnergyAlertRule(enabled = event.defaultOn, threshold = event.threshold, night = event.critical,
            delaySec = if (event == EnergyEvent.GRID_LOST || event == EnergyEvent.GRID_BACK || event == EnergyEvent.FAULT || event == EnergyEvent.HOUSE_DARK) 0 else 30)

    fun with(event: EnergyEvent, rule: EnergyAlertRule) = copy(rules = rules + (event to rule))

    fun toJson(): JSONObject = JSONObject().apply {
        put("quiet_from", quietFromHour)
        put("quiet_to", quietToHour)
        put("push_service", pushService)
        put("events", JSONObject().also { obj ->
            rules.forEach { (event, r) ->
                obj.put(event.key, JSONObject().put("enabled", r.enabled).put("sound", r.sound).put("voice", r.voice).put("push", r.push)
                    .put("delay_s", r.delaySec).put("repeat_min", r.repeatMin).put("night", r.night)
                    .apply {
                        r.threshold?.let { put("threshold", it) }
                        r.phoneEnabled?.let { put("phone_enabled", it) }
                        r.phoneAtNight?.let { put("phone_at_night", it) }
                    })
            }
        })
    }

    companion object {
        fun fromJson(json: JSONObject?): EnergyAlertConfig {
            json ?: return EnergyAlertConfig()
            val rules = LinkedHashMap<EnergyEvent, EnergyAlertRule>()
            json.optJSONObject("events")?.let { obj ->
                obj.keys().forEach { key ->
                    val event = EnergyEvent.of(key) ?: return@forEach
                    val r = obj.optJSONObject(key) ?: return@forEach
                    rules[event] = EnergyAlertRule(
                        enabled = r.optBoolean("enabled", event.defaultOn), sound = r.optBoolean("sound", true),
                        voice = r.optBoolean("voice", true), push = r.optBoolean("push", false),
                        threshold = if (r.has("threshold")) r.optDouble("threshold").takeIf { it.isFinite() } else event.threshold,
                        delaySec = r.optInt("delay_s", 0).coerceIn(0, 3_600), repeatMin = r.optInt("repeat_min", 0).coerceIn(0, 1_440),
                        night = r.optBoolean("night", event.critical),
                        phoneEnabled = if (r.has("phone_enabled")) r.optBoolean("phone_enabled") else null,
                        phoneAtNight = if (r.has("phone_at_night")) r.optBoolean("phone_at_night") else null)
                }
            }
            return EnergyAlertConfig(rules, json.optInt("quiet_from", 23).coerceIn(0, 23), json.optInt("quiet_to", 7).coerceIn(0, 23),
                json.optString("push_service").trim())
        }
    }
}

/** Защита одной команды (решение 6): свободно, подтверждение, PIN или запрет. */
internal enum class EnergyPolicy(val key: String, val title: String) {
    FREE("free", "Без подтверждения"), CONFIRM("confirm", "С подтверждением"), PIN("pin", "Подтверждение и PIN"), FORBIDDEN("forbidden", "Запрещено");
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: PIN }
}

/**
 * Одна функция управления: сущность HA, которой отдаётся команда, и где читать факт. Панель — не драйвер инвертора:
 * что умеет сущность (варианты `select`, пределы `number`), берётся из её атрибутов в HA.
 */
internal data class EnergyControlConfig(
    val id: String,
    val kind: Kind,
    val label: String,
    val entityId: String,
    /** Где читать фактическое значение; пусто — та же сущность. */
    val readbackEntity: String = "",
    val policy: EnergyPolicy = EnergyPolicy.PIN,
    /** Свои пределы уже́, чем у сущности (null — как в HA). */
    val min: Double? = null,
    val max: Double? = null,
    /** Русские подписи вариантов: «SBU» → «Солнце → АКБ → Сеть». */
    val optionLabels: Map<String, String> = emptyMap(),
    val timeoutSec: Int = 20
) {
    enum class Kind(val key: String, val title: String, val group: String) {
        PRIORITY("priority", "Приоритет питания", "mode"),
        CHARGE_SOURCE("charge_source", "Источник заряда", "charge_source"),
        CHARGE_CURRENT("charge_current", "Ток заряда", "charge"),
        RESERVE("reserve", "Резерв АКБ в инверторе", "reserve"),
        TARGET_SOC("target_soc", "Цель заряда", "charge"),
        DAY_NIGHT("day_night", "Режим день / ночь", "mode"),
        FORCE_CHARGE("force_charge", "Заряд от сети", "charge"),
        LOAD("load", "Необязательная нагрузка", "load"),
        HA_AUTOMATION("ha_automation", "Автоматизация Home Assistant", "automation"),
        CUSTOM("custom", "Своя функция", "custom");
        companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: CUSTOM }
    }

    val readback get() = readbackEntity.ifBlank { entityId }
    val domain get() = entityId.substringBefore('.', "")

    fun toJson(): JSONObject = JSONObject().put("id", id).put("kind", kind.key).put("label", label).put("entity_id", entityId)
        .put("readback", readbackEntity).put("policy", policy.key).put("timeout_s", timeoutSec)
        .apply { min?.let { put("min", it) }; max?.let { put("max", it) } }
        .put("option_labels", JSONObject().also { obj -> optionLabels.forEach { (k, v) -> obj.put(k, v) } })

    companion object {
        /** Домены, которыми панель умеет управлять. Остальные сущности для команд не принимаются. */
        val DOMAINS = setOf("select", "input_select", "number", "input_number", "switch", "input_boolean", "automation", "script")

        fun fromJson(json: JSONObject): EnergyControlConfig? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val labels = json.optJSONObject("option_labels")?.let { obj -> obj.keys().asSequence().associateWith { obj.optString(it) } }.orEmpty()
            fun number(key: String) = if (json.has(key) && !json.isNull(key)) json.optDouble(key).takeIf { it.isFinite() } else null
            return EnergyControlConfig(id, Kind.of(json.optString("kind")), json.optString("label"), json.optString("entity_id").trim(),
                json.optString("readback").trim(), EnergyPolicy.of(json.optString("policy")), number("min"), number("max"), labels,
                json.optInt("timeout_s", 20).coerceIn(5, 600))
        }
    }
}

/**
 * Правило автоматики. Исполнитель у правила один (решение 2): панель ([Executor.LOCAL]) или сервер HA
 * ([Executor.HA] — готовая автоматизация `automation.*`, которую панель только включает и выключает).
 */
internal data class EnergyRuleConfig(
    val id: String,
    val name: String,
    /** Правило разрешено владельцем под PIN. Новое, импортированное или перенесённое — всегда false. */
    val armed: Boolean = false,
    val executor: Executor = Executor.LOCAL,
    /** Для [Executor.HA]: автоматизация на сервере. */
    val haAutomation: String = "",
    /** Окно времени в минутах от полуночи; from == to — весь день; через полночь — допустимо. */
    val fromMinute: Int = 0,
    val toMinute: Int = 0,
    /** Дни недели, бит 0 — понедельник; 0 — каждый день. */
    val days: Int = 0,
    val conditions: List<Condition> = emptyList(),
    /** Что сделать: функция управления и значение. */
    val controlId: String = "",
    val value: String = "",
    val cooldownMin: Int = 30,
    /** Версия правила, которую владелец разрешил ([semanticHash]); другая — правило выключено до новой приёмки (EC-AUD-008). */
    val armedHash: String = "",
    /** В сохранённом правиле было то, что панель не поняла (час, порог, условие): разрешить его нельзя, поля сохраняются. */
    val damaged: String = ""
) {
    enum class Executor(val key: String, val title: String) {
        LOCAL("local", "Этот планшет"), HA("ha", "Сервер Home Assistant");
        companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: LOCAL }
    }

    /** Условие по показанию: «заряд АКБ < 40». Все условия правила должны выполняться одновременно. */
    data class Condition(val what: String, val below: Boolean, val value: Double)

    /**
     * Смысл правила: что, когда, при каких условиях и как часто. Имя в него не входит; пауза входит — короче пауза, чаще
     * команды, это новое разрешение (EC-REV-007).
     */
    fun semanticHash(): String = listOf(executor.key, haAutomation, fromMinute, toMinute, days, controlId, value, cooldownMin,
        conditions.joinToString(";") { "${it.what}${if (it.below) "<" else ">"}${it.value}" }).joinToString("|").let { Integer.toHexString(it.hashCode()) }

    /** Разрешено владельцем именно в этой версии и не повреждено. */
    val effectiveArmed get() = armed && damaged.isEmpty() && armedHash == semanticHash()

    /** Разрешить текущую версию правила. */
    fun armedNow(): EnergyRuleConfig = copy(armed = true, armedHash = semanticHash())

    /**
     * Почему правило нельзя разрешить; null — можно (EC-AUD-008). Ошибка не превращает правило в круглосуточное или
     * безусловное: такое правило просто не разрешается.
     */
    fun problem(config: EnergyConfig): String? {
        if (damaged.isNotEmpty()) return damaged
        conditions.forEach { c ->
            if (c.what !in SUBJECTS) return "неизвестное условие «${c.what}»"
            if (!c.value.isFinite()) return "порог условия — не число"
            if (c.what == SOC && c.value !in 0.0..100.0) return "порог заряда — от 0 до 100 %"
            if (c.what == GRID && c.value !in 0.0..1.0) return "условие сети — «есть» или «нет»"
        }
        if (executor == Executor.HA) return if (haAutomation.startsWith("automation.")) null else "не выбрана автоматизация Home Assistant"
        val control = config.controls.firstOrNull { it.id == controlId } ?: return "не выбрана функция управления"
        if (control.policy == EnergyPolicy.FORBIDDEN) return "функция «${control.label}» запрещена"
        if (value.isBlank()) return "не задано значение"
        val cap = EnergyCapabilities.of(control.kind) ?: return "функция «${control.label}» закрыта"
        // Временное действие (включить заряд от сети, нагрузку, автоматизацию) у правила планшета — без предела на стороне HA:
        // выключится, только если планшет жив. Такое правило — серверу (EC-AUD-005, D.3).
        if (cap.stop != null && value != cap.stop) return "«${control.label}: $value» — временное действие: его предел должен быть на стороне Home Assistant"
        return null
    }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("armed", armed).put("executor", executor.key)
        .put("ha_automation", haAutomation).put("from_min", fromMinute).put("to_min", toMinute).put("days", days)
        .put("control", controlId).put("value", value).put("cooldown_min", cooldownMin).put("armed_hash", armedHash)
        .put("conditions", JSONArray().also { array ->
            conditions.forEach { array.put(JSONObject().put("what", it.what).put("below", it.below).put("value", it.value)) }
        })

    companion object {
        const val SOC = "soc"
        const val GRID = "grid"
        const val PV = "pv"
        const val HOUSE = "house"
        val SUBJECTS = linkedMapOf(SOC to "Заряд АКБ, %", PV to "Солнце, Вт", HOUSE to "Дом, Вт", GRID to "Сеть есть (1) / нет (0)")

        /**
         * Разбор без молчаливых исправлений (EC-AUD-008): неверный час, порог или незнакомое условие не выбрасываются и не
         * становятся нулём — правило помечается повреждённым и не исполняется; исходный JSON сохраняется при записи.
         */
        fun fromJson(json: JSONObject): EnergyRuleConfig? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val problems = ArrayList<String>()
            val conditions = json.optJSONArray("conditions")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val c = a.optJSONObject(i) ?: run { problems += "условие №${i + 1} не читается"; return@mapNotNull null }
                    val value = c.optDouble("value").takeIf { it.isFinite() } ?: run { problems += "порог условия №${i + 1} — не число"; return@mapNotNull null }
                    val condition = Condition(c.optString("what"), c.optBoolean("below", true), value)
                    if (condition.what !in SUBJECTS) problems += "незнакомое условие «${condition.what}»"
                    condition
                }
            }.orEmpty()
            fun minute(key: String): Int {
                if (!json.has(key)) return 0
                val v = json.optInt(key, -1)
                if (v !in 0..1_439 || json.opt(key) !is Number) { problems += "неверное время ($key)"; return 0 }
                return v
            }
            val from = minute("from_min")
            val to = minute("to_min")
            return EnergyRuleConfig(id, json.optString("name"), json.optBoolean("armed", false), Executor.of(json.optString("executor")),
                json.optString("ha_automation").trim(), from, to, json.optInt("days", 0) and 0x7F, conditions, json.optString("control"), json.optString("value"),
                json.optInt("cooldown_min", 30).coerceIn(1, 1_440), json.optString("armed_hash"), problems.joinToString("; "))
        }
    }
}
