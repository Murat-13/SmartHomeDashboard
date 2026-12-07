package com.example.smarthomedashboard

import com.example.smarthomedashboard.data.TileEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Настройки плитки «Энергоцентр» (`type = energy_center`, docs/energy-center.md). Хранятся в `tile.config` под ключом
 * [KEY]; размер и прочие ключи config не трогаются. Ни одной зашитой модели оборудования или entity_id: каждая роль —
 * источники Home Assistant, выбранные владельцем (первый — основной, остальные — резервные по порядку).
 *
 * Неизвестные поля блока сохраняются как были ([raw]); блок более новой версии читается, но не переписывается
 * ([readOnly]) — редактор об этом говорит и не сохраняет.
 */
internal data class EnergyConfig(
    /** Одна энергосистема — один [systemId]: запись истории, оповещения и команды не дублируются у двух плиток. */
    val systemId: String = DEFAULT_SYSTEM,
    val inverterName: String = "Инвертор",
    /** Необязательная подпись под названием: модель и/или номинал. */
    val inverterModel: String = "",
    /** Номинал инвертора, Вт; 0 — не задан (загрузка в процентах тогда только с датчика). */
    val ratedPowerW: Double = 0.0,
    val mpptCount: Int = 2,
    val gridPhases: Int = 1,
    val batteries: List<Battery> = listOf(Battery()),
    val battery: BatteryRules = BatteryRules(),
    val grid: GridRules = GridRules(),
    val roles: Map<String, Role> = emptyMap(),
    val display: Display = Display(),
    val alerts: EnergyAlertConfig = EnergyAlertConfig(),
    val controls: List<EnergyControlConfig> = emptyList(),
    val rules: List<EnergyRuleConfig> = emptyList(),
    val smart: Smart = Smart(),
    val history: Retention = Retention(),
    val demo: Demo = Demo(),
    val readOnly: Boolean = false,
    val raw: String = "{}"
) {
    /** Источник значения роли: состояние сущности HA или её атрибут. */
    data class Source(val entityId: String, val attribute: String = "", val unit: String = "", val invert: Boolean = false)

    data class Role(
        val id: String,
        val sources: List<Source> = emptyList(),
        /** Значение, введённое вручную (только для ролей, где это уместно): показывается с пометкой и ничего не подтверждает. */
        val manual: Double? = null,
        val label: String = "",
        val decimals: Int? = null,
        val hidden: Boolean = false,
        /** Как подтверждается свежесть значения (docs/energy-center.md, «Свежесть показаний»). */
        val fresh: Freshness = Freshness()
    ) {
        val configured get() = sources.any { it.entityId.isNotBlank() } || manual != null
    }

    /**
     * Подтверждение свежести роли: [heartbeat] — сущность HA, которая обновляется, пока устройство на связи (её время,
     * а если состояние — метка времени, то она; «выкл»/«offline» — устройство не на связи); [attribute] — атрибут
     * источника с меткой времени измерения устройства. [maxAgeSec] 0 — допустимый возраст по умолчанию для роли.
     */
    data class Freshness(val heartbeat: String = "", val attribute: String = "", val maxAgeSec: Int = 0) {
        val custom get() = heartbeat.isNotBlank() || attribute.isNotBlank() || maxAgeSec > 0
    }

    data class Battery(
        val id: String = "b1",
        val name: String = "АКБ",
        val chemistry: String = "LiFePO₄",
        /** Паспортная ёмкость, кВт·ч; 0 — не задана (тогда показывается только заряд в процентах). */
        val capacityKwh: Double = 0.0,
        /** Напряжения ячеек — сущности HA в порядке номеров; число ячеек любое. */
        val cells: List<String> = emptyList()
    )

    enum class Estimation(val key: String, val title: String) {
        SOC("soc", "Заряд × ёмкость"), INTEGRAL("integral", "Счёт энергии по мощности"), ADAPTIVE("adaptive", "Адаптивный (с обучением ёмкости)");
        companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: ADAPTIVE }
    }

    data class BatteryRules(
        /** Резерв, %: ниже него энергия в «До резерва» не считается. Это расчёт панели, в инвертор не пишется. */
        val reservePct: Double = 30.0,
        val targetPct: Double = 100.0,
        val etaCharge: Double = 1.0,
        val etaDischarge: Double = 1.0,
        val estimation: Estimation = Estimation.ADAPTIVE,
        /** Мощность по модулю не больше порога — «Ожидание», точки не бегут. */
        val idleW: Double = 15.0,
        /**
         * КПД инвертора (переменный ток дома ↔ постоянный ток АКБ и солнца): только для прогноза по расходу дома.
         * [etaCharge]/[etaDischarge] — КПД самой АКБ (энергия на клеммах ↔ внутренняя). Ёмкость — внутренняя (EC-AUD-024).
         */
        val etaInverter: Double = 1.0,
        /** Ограничение мощности заряда и разряда АКБ для прогноза, Вт; 0 — без ограничения. */
        val maxChargeW: Double = 0.0,
        val maxDischargeW: Double = 0.0
    )

    /** Пороги внешней сети. Значения по умолчанию — для сети 230 В 50 Гц; меняются в редакторе. */
    data class GridRules(
        val nominalV: Double = 230.0,
        /** Напряжение ниже — «сети нет» (если нет отдельного датчика наличия). */
        val absentBelowV: Double = 90.0,
        val lowWarnV: Double = 200.0,
        val lowCritV: Double = 180.0,
        val highWarnV: Double = 245.0,
        val highCritV: Double = 255.0,
        val hysteresisV: Double = 3.0,
        val nominalHz: Double = 50.0,
        val warnHz: Double = 1.0,
        val critHz: Double = 2.5,
        /** Возврат сети подтверждается столько секунд (пропажа — сразу). */
        val returnConfirmSec: Int = 5,
        /** Основной источник возвращается после стольких секунд исправной работы. */
        val primaryRecoverSec: Int = 30
    )

    enum class Fps(val key: String, val title: String, val limit: Int) {
        AUTO("auto", "Авто", 30), F15("15", "15 кадров/с", 15), F30("30", "30 кадров/с", 30), F60("60", "60 кадров/с", 60),
        OFF("off", "Без движения", 0);
        companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: AUTO }
    }

    data class Display(
        val fps: Fps = Fps.AUTO,
        val weather: Boolean = true,
        /** Простая фраза под статусом сети: «Дом питается от солнца» (для детей и родителей). */
        val hint: Boolean = true,
        val batteryLabel: String = "",
        val showPeopleAtHome: Boolean = false,
        val homePersonIds: List<String> = emptyList()
    )

    enum class SmartMode(val key: String, val title: String) {
        OBSERVE("observe", "Наблюдение"), ADVISE("advise", "Рекомендации"), AUTO("auto", "Автоматически");
        companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: OBSERVE }
    }

    data class Smart(
        val mode: SmartMode = SmartMode.OBSERVE,
        /** Этот планшет исполняет локальные правила. После переноса настроек — всегда false, пока владелец не включит. */
        val localExecutor: Boolean = false,
        /** Ключ сервера HA, на котором автоматика была разрешена; другой сервер — снова выключено. */
        val armedInstance: String = "",
        /** Планшет, на котором автоматику разрешили: копия настроек на другом планшете команды не дублирует. */
        val armedDevice: String = "",
        val morningHour: Int = 7,
        /** Тариф, руб/кВт·ч: 0 — экономия не считается. */
        val tariffDay: Double = 0.0,
        val tariffNight: Double = 0.0,
        val nightFromHour: Int = 23,
        val nightToHour: Int = 7
    )

    data class Retention(val rawDays: Int = 7, val minuteDays: Int = 35, val hourDays: Int = 365, val dayYears: Int = 5,
                         val eventDays: Int = 365, val limitMb: Int = 200)

    data class Demo(val enabled: Boolean = false, val scenario: String = "V01")

    fun role(id: String): Role = roles[id] ?: Role(id)

    /** Настройки системы без того, что у каждой плитки своё (вид, демонстрация, сырой JSON): у плиток одной системы — одинаковые. */
    fun systemPart(): EnergyConfig = copy(display = Display(), demo = Demo(), readOnly = false, raw = "{}")

    /** Настройки системы из [source], а вид, демонстрация и незнакомые поля — свои. */
    fun withSystemOf(source: EnergyConfig): EnergyConfig = source.copy(display = display, demo = demo, readOnly = readOnly, raw = raw)

    /**
     * Отпечаток того, на чём учится ёмкость АКБ (EC-AUD-025): состав и паспорт блоков, источники заряда и мощности (с
     * обратным знаком), КПД. Другой отпечаток — прежнее обучение не наследуется (замена АКБ той же ёмкости, смена датчика).
     */
    fun batteryFingerprint(): String = buildString {
        batteries.forEach { append(it.id).append(':').append(it.capacityKwh).append(':').append(it.chemistry).append(';') }
        catalog().filter { it.node == EnergyRoles.Node.BATTERY && (it.id.endsWith("_soc") || it.id.endsWith("_power") || it.id.endsWith("_voltage") || it.id.endsWith("_current")) }
            .forEach { def -> role(def.id).sources.filter { it.entityId.isNotBlank() }.forEach { append(def.id).append('=').append(it.entityId).append('/').append(it.attribute).append('/').append(it.unit).append('/').append(it.invert).append(';') } }
        append(battery.etaCharge).append('/').append(battery.etaDischarge)
    }.let { Integer.toHexString(it.hashCode()) + "-" + it.length }

    /** Эпоха привязки датчиков: топология и источники ролей. Другая эпоха — другие физические точки (EC-AUD-017). */
    fun mappingEpoch(): String = buildString {
        append(mpptCount).append('|').append(gridPhases).append('|')
        batteries.forEach { append(it.id).append(':').append(it.cells.size).append(',') }
        roles.toSortedMap().forEach { (id, role) ->
            role.sources.filter { it.entityId.isNotBlank() }.takeIf { it.isNotEmpty() }?.let { sources ->
                append(id).append('=').append(sources.joinToString("+") { "${it.entityId.trim()}/${it.attribute}/${it.unit}/${it.invert}" }).append(';')
            }
        }
    }.let { Integer.toHexString(it.hashCode()) + "-" + it.length }
    fun withRole(role: Role): EnergyConfig = copy(roles = roles + (role.id to role))
    val capacityKwh: Double get() = batteries.sumOf { it.capacityKwh.coerceAtLeast(0.0) }

    /** Роли, которые есть у этой топологии (число MPPT, АКБ и фаз задаёт владелец). */
    fun catalog(): List<EnergyRoles.Def> = EnergyRoles.catalog(mpptCount, batteries.size, gridPhases)

    /** Сущности HA, от которых зависит плитка: все источники ролей, ячейки, управление и правила. */
    val entityIds: Set<String> get() = LinkedHashSet<String>().also { ids ->
        roles.values.forEach { role ->
            role.sources.forEach { if (it.entityId.isNotBlank()) ids += it.entityId.trim() }
            if (role.fresh.heartbeat.isNotBlank()) ids += role.fresh.heartbeat.trim()
        }
        batteries.forEach { battery -> battery.cells.forEach { if (it.isNotBlank()) ids += it.trim() } }
        controls.forEach { control -> listOf(control.entityId, control.readbackEntity).forEach { if (it.isNotBlank()) ids += it.trim() } }
        rules.forEach { rule -> if (rule.haAutomation.isNotBlank()) ids += rule.haAutomation.trim() }
    }

    /**
     * JSON блока. Неизвестные поля прежнего JSON ([raw]) сохраняются и во вложенных объектах (EC-AUD-036): известные ключи
     * пишутся поверх старого объекта, элементы массивов сопоставляются по id (роли, АКБ, управление, правила) или по
     * сущности (источники роли).
     */
    fun toJson(): JSONObject {
        val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        fun old(key: String): JSONObject = json.optJSONObject(key)?.let { JSONObject(it.toString()) } ?: JSONObject()
        fun oldById(array: JSONArray?, key: String = "id"): Map<String, JSONObject> = buildMap {
            if (array != null) for (i in 0 until array.length()) array.optJSONObject(i)?.let { o -> o.optString(key).takeIf { it.isNotBlank() }?.let { put(it, o) } }
        }
        json.put("version", VERSION)
        json.put("system_id", systemId)
        json.put("inverter", old("inverter").put("name", inverterName).put("model", inverterModel).put("rated_w", ratedPowerW))
        val oldTopology = old("topology")
        val oldBatteries = oldById(oldTopology.optJSONArray("batteries"))
        json.put("topology", oldTopology.put("mppt", mpptCount).put("grid_phases", gridPhases)
            .put("batteries", JSONArray().also { array ->
                batteries.forEach { b ->
                    array.put((oldBatteries[b.id]?.let { JSONObject(it.toString()) } ?: JSONObject()).put("id", b.id).put("name", b.name).put("chemistry", b.chemistry)
                        .put("capacity_kwh", b.capacityKwh).put("cells", JSONArray(b.cells)))
                }
            }))
        json.put("battery", old("battery").put("reserve_pct", battery.reservePct).put("target_pct", battery.targetPct)
            .put("eta_charge", battery.etaCharge).put("eta_discharge", battery.etaDischarge)
            .put("estimation", battery.estimation.key).put("idle_w", battery.idleW).put("eta_inverter", battery.etaInverter)
            .put("max_charge_w", battery.maxChargeW).put("max_discharge_w", battery.maxDischargeW))
        json.put("grid", old("grid").put("nominal_v", grid.nominalV).put("absent_below_v", grid.absentBelowV)
            .put("low_warn_v", grid.lowWarnV).put("low_crit_v", grid.lowCritV).put("high_warn_v", grid.highWarnV)
            .put("high_crit_v", grid.highCritV).put("hysteresis_v", grid.hysteresisV).put("nominal_hz", grid.nominalHz)
            .put("warn_hz", grid.warnHz).put("crit_hz", grid.critHz).put("return_confirm_s", grid.returnConfirmSec)
            .put("primary_recover_s", grid.primaryRecoverSec))
        val oldRoles = old("roles")
        json.put("roles", JSONObject().also { obj ->
            roles.values.filter { it.configured || it.label.isNotBlank() || it.hidden || it.decimals != null || it.fresh.custom }.forEach { role ->
                val previous = oldRoles.optJSONObject(role.id)?.let { JSONObject(it.toString()) } ?: JSONObject()
                val oldSources = oldById(previous.optJSONArray("sources"), "entity_id")
                obj.put(role.id, previous.apply {
                    put("sources", JSONArray().also { array ->
                        role.sources.filter { it.entityId.isNotBlank() }.forEach { s ->
                            array.put((oldSources[s.entityId.trim()]?.let { JSONObject(it.toString()) } ?: JSONObject())
                                .put("entity_id", s.entityId.trim()).put("attribute", s.attribute).put("unit", s.unit).put("invert", s.invert))
                        }
                    })
                    if (role.manual != null) put("manual", role.manual) else remove("manual")
                    put("label", role.label)
                    if (role.decimals != null) put("decimals", role.decimals) else remove("decimals")
                    put("hidden", role.hidden)
                    if (role.fresh.custom) put("fresh", (optJSONObject("fresh") ?: JSONObject()).put("heartbeat", role.fresh.heartbeat.trim())
                        .put("attribute", role.fresh.attribute.trim()).put("max_age_s", role.fresh.maxAgeSec)) else remove("fresh")
                })
            }
        })
        json.put("display", old("display").put("fps", display.fps.key).put("weather", display.weather).put("hint", display.hint)
            .put("battery_label", display.batteryLabel).put("show_people_at_home", display.showPeopleAtHome)
            .put("home_person_ids", JSONArray(display.homePersonIds)))
        json.put("alerts", alerts.toJson().let { known -> old("alerts").also { o -> known.keys().forEach { k -> o.put(k, known.get(k)) } } })
        val oldControls = oldById(json.optJSONArray("controls"))
        json.put("controls", JSONArray().also { array -> controls.forEach { c -> array.put(merge(oldControls[c.id], c.toJson())) } })
        val oldRules = oldById(json.optJSONArray("rules"))
        // Повреждённое правило пишется как было (снимается только разрешение): непонятое панелью не теряется (EC-AUD-008).
        json.put("rules", JSONArray().also { array -> rules.forEach { r ->
            val previous = oldRules[r.id]
            array.put(if (r.damaged.isNotEmpty() && previous != null) JSONObject(previous.toString()).put("armed", r.armed) else merge(previous, r.toJson()))
        } })
        json.put("smart", old("smart").put("mode", smart.mode.key).put("local_executor", smart.localExecutor)
            .put("armed_instance", smart.armedInstance).put("armed_device", smart.armedDevice).put("morning_hour", smart.morningHour)
            .put("tariff_day", smart.tariffDay).put("tariff_night", smart.tariffNight)
            .put("night_from", smart.nightFromHour).put("night_to", smart.nightToHour))
        json.put("history", old("history").put("raw_days", history.rawDays).put("minute_days", history.minuteDays)
            .put("hour_days", history.hourDays).put("day_years", history.dayYears).put("event_days", history.eventDays)
            .put("limit_mb", history.limitMb))
        json.put("demo", old("demo").put("enabled", demo.enabled).put("scenario", demo.scenario))
        return json
    }

    /** Известные ключи [known] поверх прежнего объекта [previous]: незнакомые поля прежнего остаются. */
    private fun merge(previous: JSONObject?, known: JSONObject): JSONObject {
        val result = previous?.let { JSONObject(it.toString()) } ?: JSONObject()
        known.keys().forEach { k -> result.put(k, known.get(k)) }
        return result
    }

    /** Блок [KEY] записывается в config плитки; остальные ключи остаются как были. Блок новой версии не трогается. */
    fun writeTo(config: String): String {
        val json = try { JSONObject(config) } catch (_: Exception) { JSONObject() }
        if (readOnly) return json.toString()
        return json.put(KEY, toJson()).toString()
    }

    /**
     * Настройки после переноса на другой планшет или сервер HA: автоматика и локальный исполнитель выключены,
     * правила сняты с охраны — пока владелец не включит заново (docs/energy-center.md, «Перенос»).
     */
    fun disarmed(): EnergyConfig = copy(smart = smart.copy(mode = SmartMode.OBSERVE, localExecutor = false, armedInstance = "", armedDevice = ""),
        rules = rules.map { it.copy(armed = false) })

    val hasLocalPermissions: Boolean
        get() = smart.mode == SmartMode.AUTO || smart.localExecutor || smart.armedInstance.isNotBlank() ||
            smart.armedDevice.isNotBlank() || rules.any { it.armed && it.executor == EnergyRuleConfig.Executor.LOCAL }

    /** Меняет только локальные разрешения. Поля будущих расширений и привязки правил остаются в исходном JSON. */
    fun stopLocalRulesIn(config: String): String {
        if (readOnly || !hasLocalPermissions) return config
        val json = JSONObject(config)
        val block = json.getJSONObject(KEY)
        val settings = block.optJSONObject("smart") ?: JSONObject().also { block.put("smart", it) }
        settings.put("mode", SmartMode.OBSERVE.key).put("local_executor", false).put("armed_instance", "").put("armed_device", "")
        block.optJSONArray("rules")?.let { rules ->
            for (i in 0 until rules.length()) {
                val rule = rules.optJSONObject(i) ?: continue
                if (EnergyRuleConfig.Executor.of(rule.optString("executor")) == EnergyRuleConfig.Executor.LOCAL && rule.optBoolean("armed")) {
                    rule.put("armed", false)
                }
            }
        }
        return json.toString()
    }

    companion object {
        const val TYPE = "energy_center"
        const val KEY = "energy_center"
        const val VERSION = 1
        const val DEFAULT_TITLE = "Энергоцентр"
        const val DEFAULT_SYSTEM = "main"
        const val DEFAULT_WIDTH = 960
        const val DEFAULT_HEIGHT = 540
        const val MAX_MPPT = 8
        const val MAX_BATTERIES = 6

        /** Нет блока или он повреждён — пустой шаблон; запись только при сохранении. */
        fun from(config: String): EnergyConfig {
            val json = try { JSONObject(config).optJSONObject(KEY) } catch (_: Exception) { null } ?: return EnergyConfig()
            return fromJson(json)
        }

        fun fromJson(json: JSONObject): EnergyConfig {
            fun num(obj: JSONObject?, key: String, default: Double, min: Double = Double.NEGATIVE_INFINITY, max: Double = Double.POSITIVE_INFINITY) =
                (obj?.optDouble(key, default) ?: default).takeIf { it.isFinite() && it in min..max } ?: default
            val inverter = json.optJSONObject("inverter")
            val topology = json.optJSONObject("topology")
            val batteryJson = json.optJSONObject("battery")
            val gridJson = json.optJSONObject("grid")
            val displayJson = json.optJSONObject("display")
            val smartJson = json.optJSONObject("smart")
            val historyJson = json.optJSONObject("history")
            val demoJson = json.optJSONObject("demo")
            val batteries = topology?.optJSONArray("batteries")?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    val b = array.optJSONObject(i) ?: return@mapNotNull null
                    Battery(
                        id = b.optString("id").ifBlank { "b${i + 1}" },
                        name = b.optString("name").ifBlank { if (i == 0) "АКБ" else "АКБ ${i + 1}" },
                        chemistry = b.optString("chemistry"),
                        capacityKwh = num(b, "capacity_kwh", 0.0, 0.0, 100_000.0),
                        cells = b.optJSONArray("cells")?.let { c -> (0 until c.length()).map { c.optString(it).trim() }.filter { it.isNotEmpty() } }.orEmpty()
                    )
                }.distinctBy { it.id }.take(MAX_BATTERIES)
            }?.takeIf { it.isNotEmpty() } ?: listOf(Battery())
            val roles = LinkedHashMap<String, Role>()
            json.optJSONObject("roles")?.let { obj ->
                obj.keys().forEach { id ->
                    val r = obj.optJSONObject(id) ?: return@forEach
                    val sources = r.optJSONArray("sources")?.let { array ->
                        (0 until array.length()).mapNotNull { i ->
                            val s = array.optJSONObject(i) ?: return@mapNotNull null
                            val entity = s.optString("entity_id").trim()
                            if (entity.isEmpty()) null else Source(entity, s.optString("attribute").trim(), s.optString("unit").trim(), s.optBoolean("invert", false))
                        }
                    }.orEmpty()
                    val manual = if (r.has("manual") && !r.isNull("manual")) r.optDouble("manual").takeIf { it.isFinite() } else null
                    val fresh = r.optJSONObject("fresh")?.let { f ->
                        Freshness(f.optString("heartbeat").trim(), f.optString("attribute").trim(), f.optInt("max_age_s", 0).coerceIn(0, 7 * 86_400))
                    } ?: Freshness()
                    roles[id] = Role(id, sources, manual, r.optString("label"),
                        if (r.has("decimals") && !r.isNull("decimals")) r.optInt("decimals").coerceIn(0, 4) else null, r.optBoolean("hidden", false), fresh)
                }
            }
            val reserve = num(batteryJson, "reserve_pct", 30.0, 0.0, 100.0)
            val target = num(batteryJson, "target_pct", 100.0, 0.0, 100.0).coerceAtLeast(reserve)
            val defaults = GridRules()
            return EnergyConfig(
                systemId = json.optString("system_id").ifBlank { DEFAULT_SYSTEM },
                inverterName = inverter?.optString("name")?.takeIf { it.isNotBlank() } ?: "Инвертор",
                inverterModel = inverter?.optString("model").orEmpty(),
                ratedPowerW = num(inverter, "rated_w", 0.0, 0.0, 10_000_000.0),
                mpptCount = (topology?.optInt("mppt", 2) ?: 2).coerceIn(0, MAX_MPPT),
                gridPhases = if ((topology?.optInt("grid_phases", 1) ?: 1) == 3) 3 else 1,
                batteries = batteries,
                battery = BatteryRules(reserve, target,
                    num(batteryJson, "eta_charge", 1.0, 0.01, 1.0), num(batteryJson, "eta_discharge", 1.0, 0.01, 1.0),
                    Estimation.of(batteryJson?.optString("estimation")), num(batteryJson, "idle_w", 15.0, 0.0, 10_000.0),
                    num(batteryJson, "eta_inverter", 1.0, 0.01, 1.0), num(batteryJson, "max_charge_w", 0.0, 0.0, 10_000_000.0),
                    num(batteryJson, "max_discharge_w", 0.0, 0.0, 10_000_000.0)),
                grid = GridRules(
                    num(gridJson, "nominal_v", defaults.nominalV, 1.0, 100_000.0), num(gridJson, "absent_below_v", defaults.absentBelowV, 0.0, 100_000.0),
                    num(gridJson, "low_warn_v", defaults.lowWarnV, 0.0), num(gridJson, "low_crit_v", defaults.lowCritV, 0.0),
                    num(gridJson, "high_warn_v", defaults.highWarnV, 0.0), num(gridJson, "high_crit_v", defaults.highCritV, 0.0),
                    num(gridJson, "hysteresis_v", defaults.hysteresisV, 0.0, 100.0), num(gridJson, "nominal_hz", defaults.nominalHz, 1.0, 1_000.0),
                    num(gridJson, "warn_hz", defaults.warnHz, 0.0), num(gridJson, "crit_hz", defaults.critHz, 0.0),
                    (gridJson?.optInt("return_confirm_s", defaults.returnConfirmSec) ?: defaults.returnConfirmSec).coerceIn(0, 3_600),
                    (gridJson?.optInt("primary_recover_s", defaults.primaryRecoverSec) ?: defaults.primaryRecoverSec).coerceIn(0, 3_600)),
                roles = roles,
                display = Display(
                    fps = Fps.of(displayJson?.optString("fps")),
                    weather = displayJson?.optBoolean("weather", true) ?: true,
                    hint = displayJson?.optBoolean("hint", true) ?: true,
                    batteryLabel = displayJson?.optString("battery_label").orEmpty(),
                    showPeopleAtHome = displayJson?.optBoolean("show_people_at_home") == true,
                    homePersonIds = displayJson?.optJSONArray("home_person_ids")?.let { ids ->
                        (0 until ids.length()).map { ids.optString(it).trim() }
                            .filter(EnergyHomePresence::isPersonId).distinct()
                    }.orEmpty()
                ),
                alerts = EnergyAlertConfig.fromJson(json.optJSONObject("alerts")),
                controls = json.optJSONArray("controls")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(EnergyControlConfig::fromJson) } }
                    .orEmpty().distinctBy { it.id },
                rules = json.optJSONArray("rules")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(EnergyRuleConfig::fromJson) } }
                    .orEmpty().distinctBy { it.id },
                smart = Smart(SmartMode.of(smartJson?.optString("mode")), smartJson?.optBoolean("local_executor", false) ?: false,
                    smartJson?.optString("armed_instance").orEmpty(), smartJson?.optString("armed_device").orEmpty(),
                    (smartJson?.optInt("morning_hour", 7) ?: 7).coerceIn(0, 23),
                    num(smartJson, "tariff_day", 0.0, 0.0), num(smartJson, "tariff_night", 0.0, 0.0),
                    (smartJson?.optInt("night_from", 23) ?: 23).coerceIn(0, 23), (smartJson?.optInt("night_to", 7) ?: 7).coerceIn(0, 23)),
                history = Retention((historyJson?.optInt("raw_days", 7) ?: 7).coerceIn(1, 60), (historyJson?.optInt("minute_days", 35) ?: 35).coerceIn(1, 400),
                    (historyJson?.optInt("hour_days", 365) ?: 365).coerceIn(1, 3_660), (historyJson?.optInt("day_years", 5) ?: 5).coerceIn(1, 30),
                    (historyJson?.optInt("event_days", 365) ?: 365).coerceIn(1, 3_660), (historyJson?.optInt("limit_mb", 200) ?: 200).coerceIn(10, 5_000)),
                demo = Demo(demoJson?.optBoolean("enabled", false) ?: false, demoJson?.optString("scenario")?.takeIf { it.isNotBlank() } ?: "V01"),
                readOnly = json.optInt("version", VERSION) > VERSION,
                raw = json.toString()
            )
        }

        /** Config новой плитки: 16:9 и пустой шаблон; посторонние ключи и уже заданный размер сохраняются. */
        fun newTileConfig(existing: String = "{}"): String {
            val json = try { JSONObject(existing) } catch (_: Exception) { JSONObject() }
            if (!json.has("button_size")) json.put("button_size", DEFAULT_WIDTH)
            if (!json.has("widget_height")) json.put("widget_height", DEFAULT_HEIGHT)
            if (!json.has(KEY)) json.put(KEY, EnergyConfig().toJson())
            return json.toString()
        }

        /** Настройки не «на охране»: импорт их не трогает. */
        private fun armed(config: EnergyConfig) = config.smart.mode != SmartMode.OBSERVE || config.smart.localExecutor || config.rules.any { it.armed }

        /**
         * Список плиток из файла копии или с другого планшета: у «Энергоцентра» автоматика выключается и правила снимаются с
         * разрешения — пока владелец не включит заново на этом планшете. Если снимать нечего, текст возвращается как был.
         */
        fun disarmTiles(tilesJson: String): String {
            val array = try { JSONArray(tilesJson) } catch (_: Exception) { return tilesJson }
            var changed = false
            for (i in 0 until array.length()) {
                val tile = array.optJSONObject(i) ?: continue
                if (tile.optString("type") != TYPE) continue
                val text = tile.optString("config")
                val config = from(text)
                if (config.readOnly || !armed(config)) continue
                tile.put("config", config.disarmed().writeTo(text))
                changed = true
            }
            return if (changed) array.toString() else tilesJson
        }

        fun entityIds(tiles: List<TileEntity>): Set<String> =
            tiles.filter { it.type == TYPE }.flatMapTo(LinkedHashSet()) { from(it.config).entityIds }
    }
}

/** Каталог ролей «Энергоцентра»: что измеряется, в чём и к какому узлу схемы относится. */
internal object EnergyRoles {
    enum class Kind(val unit: String) {
        POWER("Вт"), VOLTAGE("В"), CURRENT("А"), FREQUENCY("Гц"), ENERGY("кВт·ч"), PERCENT("%"), TEMPERATURE("°C"),
        APPARENT("ВА"), BINARY(""), TEXT(""), NUMBER("")
    }

    enum class Node(val title: String) { GRID("Внешняя сеть"), HOUSE("Дом"), INVERTER("Инвертор"), PV("Солнце"), BATTERY("АКБ"), WEATHER("Погода") }

    data class Def(val id: String, val node: Node, val kind: Kind, val label: String,
                   /** Значение можно ввести вручную (оценка с пометкой). */
                   val manual: Boolean = false, val hint: String = "")

    const val GRID_PRESENT = "grid_present"
    const val GRID_POWER = "grid_power"
    const val GRID_VOLTAGE = "grid_voltage"
    const val GRID_CURRENT = "grid_current"
    const val GRID_FREQUENCY = "grid_frequency"
    const val GRID_IMPORT = "grid_energy_import"
    const val GRID_EXPORT = "grid_energy_export"
    const val HOUSE_POWERED = "house_powered"
    const val HOUSE_POWER = "house_power"
    const val HOUSE_VOLTAGE = "house_voltage"
    const val HOUSE_CURRENT = "house_current"
    const val HOUSE_FREQUENCY = "house_frequency"
    const val HOUSE_APPARENT = "house_apparent"
    const val HOUSE_ENERGY = "house_energy"
    const val HOUSE_LIGHT = "house_light"
    const val BYPASS = "bypass_external"
    const val INV_MODE = "inv_mode"
    const val INV_ONLINE = "inv_online"
    const val INV_FAULT = "inv_fault"
    const val INV_WARNING = "inv_warning"
    const val INV_TEMPERATURE = "inv_temperature"
    const val INV_LOAD = "inv_load_percent"
    const val PV_POWER = "pv_power"
    const val PV_ENERGY = "pv_energy"
    const val BAT_POWER = "bat_power"
    const val BAT_VOLTAGE = "bat_voltage"
    const val BAT_CURRENT = "bat_current"
    const val BAT_SOC = "bat_soc"
    const val BAT_TEMPERATURE = "bat_temperature"
    const val BAT_SOH = "bat_soh"
    const val BAT_CYCLES = "bat_cycles"
    const val BAT_CELL_MIN = "bat_cell_min"
    const val BAT_CELL_MAX = "bat_cell_max"
    const val BAT_CHARGE_ENERGY = "bat_energy_charge"
    const val BAT_DISCHARGE_ENERGY = "bat_energy_discharge"
    const val BAT_FAULT = "bat_fault"
    const val WEATHER = "weather"
    const val SUN = "sun"
    const val PV_FORECAST = "pv_forecast"

    /**
     * Допустимый возраст значения без heartbeat, с: столько число может не обновляться в HA, прежде чем станет
     * «не подтверждено». Мощности, напряжения, токи и частота — 30 мин (они дрожат и обновляются часто), заряд АКБ — 3 ч;
     * счётчики, температуры, датчики «да/нет» и тексты — без предела (меняются редко по природе). 0 — без предела.
     */
    fun defaultMaxAgeSec(def: Def): Int = when {
        def.kind == Kind.PERCENT && def.id.endsWith("_soc") -> 3 * 3_600
        def.kind == Kind.POWER || def.kind == Kind.APPARENT || def.kind == Kind.VOLTAGE || def.kind == Kind.CURRENT ||
            def.kind == Kind.FREQUENCY -> 30 * 60
        else -> 0
    }

    fun pv(index: Int, what: String) = "pv${index}_$what"
    /** Роль отдельного блока АКБ (со второго; первый и общая шина — без номера). */
    fun bat(index: Int, what: String) = if (index <= 1) "bat_$what" else "bat${index}_$what"
    fun phase(base: String, phase: Int) = if (phase <= 1) base else "${base}_l$phase"
    /** Мощность одной фазы трёхфазной сети (общая — [GRID_POWER]). */
    fun phasePower(phase: Int) = "grid_power_p$phase"

    fun catalog(mppt: Int, batteries: Int, phases: Int): List<Def> = buildList {
        add(Def(GRID_PRESENT, Node.GRID, Kind.BINARY, "Сеть есть (датчик)", hint = "Независимый датчик или контакт: «вкл» — сеть есть. Без него наличие сети определяется по напряжению."))
        for (p in 1..phases) {
            val suffix = if (phases == 3) " L$p" else ""
            add(Def(phase(GRID_VOLTAGE, p), Node.GRID, Kind.VOLTAGE, "Сеть — напряжение$suffix"))
            if (phases == 3) add(Def(phasePower(p), Node.GRID, Kind.POWER, "Сеть — мощность$suffix"))
            add(Def(phase(GRID_CURRENT, p), Node.GRID, Kind.CURRENT, "Сеть — ток$suffix"))
        }
        add(Def(GRID_POWER, Node.GRID, Kind.POWER, if (phases == 3) "Сеть — мощность, всего" else "Сеть — мощность",
            hint = "Плюс — берём из сети, минус — отдаём. Если у датчика наоборот — включите «обратный знак»." +
                if (phases == 3) " Если не задана — сумма фаз." else ""))
        add(Def(GRID_FREQUENCY, Node.GRID, Kind.FREQUENCY, "Сеть — частота"))
        add(Def(GRID_IMPORT, Node.GRID, Kind.ENERGY, "Сеть — счётчик взятого"))
        add(Def(GRID_EXPORT, Node.GRID, Kind.ENERGY, "Сеть — счётчик отданного"))

        add(Def(HOUSE_POWERED, Node.HOUSE, Kind.BINARY, "Дом под напряжением (датчик)", hint = "Без него питание дома определяется по напряжению выхода."))
        add(Def(HOUSE_POWER, Node.HOUSE, Kind.POWER, "Дом — мощность"))
        add(Def(HOUSE_VOLTAGE, Node.HOUSE, Kind.VOLTAGE, "Дом — напряжение"))
        add(Def(HOUSE_CURRENT, Node.HOUSE, Kind.CURRENT, "Дом — ток"))
        add(Def(HOUSE_FREQUENCY, Node.HOUSE, Kind.FREQUENCY, "Дом — частота"))
        add(Def(HOUSE_APPARENT, Node.HOUSE, Kind.APPARENT, "Дом — полная мощность"))
        add(Def(HOUSE_ENERGY, Node.HOUSE, Kind.ENERGY, "Дом — счётчик энергии"))
        add(Def(HOUSE_LIGHT, Node.HOUSE, Kind.BINARY, "Свет в окне", hint = "Любой свет в доме: горит — окно на картинке светится."))
        add(Def(BYPASS, Node.HOUSE, Kind.BINARY, "Ручной байпас включён", hint = "Только датчик положения настоящего переключателя в обход инвертора."))

        add(Def(INV_MODE, Node.INVERTER, Kind.TEXT, "Режим работы"))
        add(Def(INV_ONLINE, Node.INVERTER, Kind.BINARY, "Инвертор на связи"))
        add(Def(INV_FAULT, Node.INVERTER, Kind.TEXT, "Авария"))
        add(Def(INV_WARNING, Node.INVERTER, Kind.TEXT, "Предупреждение"))
        add(Def(INV_TEMPERATURE, Node.INVERTER, Kind.TEMPERATURE, "Температура инвертора"))
        add(Def(INV_LOAD, Node.INVERTER, Kind.PERCENT, "Загрузка инвертора"))

        add(Def(PV_POWER, Node.PV, Kind.POWER, "Солнце — мощность, всего", hint = "Если не задана — сумма входов."))
        add(Def(PV_ENERGY, Node.PV, Kind.ENERGY, "Солнце — счётчик выработки"))
        for (i in 1..mppt) {
            add(Def(pv(i, "power"), Node.PV, Kind.POWER, "P$i — мощность"))
            add(Def(pv(i, "voltage"), Node.PV, Kind.VOLTAGE, "P$i — напряжение"))
            add(Def(pv(i, "current"), Node.PV, Kind.CURRENT, "P$i — ток"))
        }
        add(Def(PV_FORECAST, Node.PV, Kind.ENERGY, "Прогноз выработки на завтра", hint = "Готовый датчик прогноза из HA, если есть."))

        for (i in 1..batteries) {
            val name = if (batteries == 1) "АКБ" else if (i == 1) "АКБ 1 / общая шина" else "АКБ $i"
            add(Def(bat(i, "soc"), Node.BATTERY, Kind.PERCENT, "$name — заряд"))
            add(Def(bat(i, "power"), Node.BATTERY, Kind.POWER, "$name — мощность", hint = "Плюс — заряд, минус — разряд. Если не задана — напряжение × ток."))
            add(Def(bat(i, "voltage"), Node.BATTERY, Kind.VOLTAGE, "$name — напряжение"))
            add(Def(bat(i, "current"), Node.BATTERY, Kind.CURRENT, "$name — ток"))
            add(Def(bat(i, "temperature"), Node.BATTERY, Kind.TEMPERATURE, "$name — температура"))
            add(Def(bat(i, "soh"), Node.BATTERY, Kind.PERCENT, "$name — здоровье (BMS)"))
            add(Def(bat(i, "cycles"), Node.BATTERY, Kind.NUMBER, "$name — циклы"))
            add(Def(bat(i, "cell_min"), Node.BATTERY, Kind.VOLTAGE, "$name — ячейка, минимум"))
            add(Def(bat(i, "cell_max"), Node.BATTERY, Kind.VOLTAGE, "$name — ячейка, максимум"))
            add(Def(bat(i, "fault"), Node.BATTERY, Kind.TEXT, "$name — защита BMS"))
        }
        add(Def(BAT_CHARGE_ENERGY, Node.BATTERY, Kind.ENERGY, "АКБ — счётчик заряда"))
        add(Def(BAT_DISCHARGE_ENERGY, Node.BATTERY, Kind.ENERGY, "АКБ — счётчик разряда"))

        add(Def(WEATHER, Node.WEATHER, Kind.TEXT, "Погода", hint = "Сущность weather.* из HA."))
        add(Def(SUN, Node.WEATHER, Kind.TEXT, "Солнце над горизонтом", hint = "Обычно sun.sun."))
    }
}
