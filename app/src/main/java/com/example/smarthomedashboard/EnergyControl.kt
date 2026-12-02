package com.example.smarthomedashboard

import org.json.JSONObject
import kotlin.math.abs

/** До приёмки защиты управления Энергоцентр работает в режиме наблюдения. */
internal object EnergyWritePolicy {
    val blockedReason: String? = "В этой версии Энергоцентр только наблюдает. Управление через Home Assistant отключено."
}

/**
 * Что разрешено функции управления по её назначению (EC-AUD-002, 003, 011): домены HA, ожидаемая единица и показания,
 * без которых команда не уходит. Своя функция ([EnergyControlConfig.Kind.CUSTOM]) и скрипты закрыты: их действие панель
 * не может ни описать, ни проверить. Записи в BMS запрещены любым путём.
 */
internal object EnergyCapabilities {
    enum class Need(val title: String) {
        SOC("свежий заряд АКБ"), GRID("известное состояние сети"), GRID_PRESENT("сеть есть и в норме"), NO_FAULT("подтверждённое отсутствие аварии")
    }

    class Cap(val domains: Set<String>, val unit: String? = null, val needs: Set<Need> = emptySet(),
              /** Значение безопасной остановки: для него обязательных показаний нет (выключить — можно всегда). */
              val stop: String? = null, val needsOn: Set<Need> = needs)

    private val SELECT = setOf("select", "input_select")
    private val NUMBER = setOf("number", "input_number")
    private val SWITCH = setOf("switch", "input_boolean")

    fun of(kind: EnergyControlConfig.Kind): Cap? = when (kind) {
        EnergyControlConfig.Kind.PRIORITY -> Cap(SELECT, needs = setOf(Need.SOC, Need.GRID, Need.NO_FAULT))
        EnergyControlConfig.Kind.CHARGE_SOURCE -> Cap(SELECT, needs = setOf(Need.SOC, Need.GRID, Need.NO_FAULT))
        EnergyControlConfig.Kind.CHARGE_CURRENT -> Cap(NUMBER, unit = "A", needs = setOf(Need.SOC, Need.NO_FAULT))
        EnergyControlConfig.Kind.RESERVE -> Cap(NUMBER, unit = "%", needs = setOf(Need.SOC))
        EnergyControlConfig.Kind.TARGET_SOC -> Cap(NUMBER, unit = "%", needs = setOf(Need.SOC))
        EnergyControlConfig.Kind.DAY_NIGHT -> Cap(SELECT, needs = setOf(Need.GRID))
        EnergyControlConfig.Kind.FORCE_CHARGE -> Cap(SWITCH, needs = setOf(Need.SOC, Need.GRID_PRESENT, Need.NO_FAULT), stop = "off")
        EnergyControlConfig.Kind.LOAD -> Cap(SWITCH, needs = setOf(Need.SOC, Need.GRID), stop = "off")
        EnergyControlConfig.Kind.HA_AUTOMATION -> Cap(setOf("automation"), needs = setOf(Need.SOC, Need.GRID, Need.NO_FAULT), stop = "off")
        EnergyControlConfig.Kind.CUSTOM -> null
    }

    /** Чего не хватает для команды [value]; пусто — можно. Безопасная остановка показаний не требует. */
    fun missing(cap: Cap, value: String, state: EnergyState?): List<Need> {
        if (cap.stop != null && value == cap.stop) return emptyList()
        return cap.needsOn.filter { need -> state == null || state.link != EnergyState.Link.OK || !met(need, state) }
    }

    private fun met(need: Need, s: EnergyState): Boolean = when (need) {
        Need.SOC -> s.battery.soc.live != null
        Need.GRID -> s.grid.status == EnergyState.GridStatus.PRESENT || s.grid.status == EnergyState.GridStatus.ABSENT
        Need.GRID_PRESENT -> s.grid.status == EnergyState.GridStatus.PRESENT
        // «Аварии нет» — только если её есть кому показать: без датчика аварии отсутствие аварии не подтверждено (EC-REV-002).
        Need.NO_FAULT -> s.inverter.faultWatched && s.inverter.fault == null && !s.inverter.faultUnknown
    }

    /** Сущность принадлежит BMS: так названа или служит показанием АКБ/ячеек этой системы. Записи в неё запрещены. */
    fun bms(config: EnergyConfig, entityId: String, friendlyName: String?): Boolean {
        val id = entityId.trim()
        if (id.lowercase().contains("bms") || friendlyName?.lowercase()?.contains("bms") == true) return true
        val batteryRoles = config.catalog().filter { it.node == EnergyRoles.Node.BATTERY }.map { it.id }.toSet()
        if (config.roles.any { (role, r) -> role in batteryRoles && r.sources.any { it.entityId.trim() == id } }) return true
        return config.batteries.any { b -> b.cells.any { it.trim() == id } }
    }
}

/**
 * Команды «Энергоцентра» через Home Assistant (docs/energy-center.md, «Управление»). Панель — не драйвер оборудования:
 * она умеет только то, что умеет выбранная владельцем сущность (`select`, `number`, `switch`, `input_*`, `automation`,
 * `script`), и считает команду выполненной только когда HA показал нужное значение (обратное чтение).
 *
 * Правила: одна команда — один вызов службы; без оптимистичной подмены значения; ответ HA «принято» — ещё не «выполнено»;
 * после обрыва связи, отказа или тайм-аута команда сама не повторяется; пока команда ждёт, вторая в ту же сущность или
 * в ту же группу (режим, заряд…) не уходит. Запрет ([EnergyPolicy.FORBIDDEN]) действует здесь, а не только на кнопке.
 */
internal class EnergyCommands(
    private val send: (domain: String, service: String, entityId: String, data: Map<String, Any>, result: (ServiceCommandResult) -> Unit) -> Boolean,
    private val inputs: () -> EnergyInputs,
    /** Команда старой плитки (например, приоритет «Инвертора») уже ждёт подтверждения по этой сущности. */
    private val foreignPending: (String) -> Boolean = { false },
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val generation: () -> Int = { 0 },
    val writeBlockedReason: String? = EnergyWritePolicy.blockedReason,
    /** Последнее состояние энергосистемы (обязательные показания команды); null — не считалось. */
    private val state: (systemId: String) -> EnergyState? = { null },
    /** Опознанный сервер HA этой сессии; null — карантин: команды не уходят (EC-AUD-004). */
    private val server: () -> String? = { null },
    /** Часы планшета, мс UTC: факт должен быть новее отправки (EC-AUD-009). */
    private val wallNow: () -> Long = { System.currentTimeMillis() }
) {
    val canWrite get() = writeBlockedReason == null
    enum class Phase(val title: String) {
        SENDING("Отправка…"), WAITING("Ждём подтверждения…"), DONE("Выполнено"), FAILED("Ошибка"), UNCONFIRMED("Не подтверждено"),
        /** HA принял запуск, а наблюдаемого результата нет: не «выполнено» (EC-AUD-010). */
        STARTED("Запущено — результат неизвестен")
    }

    data class Status(val phase: Phase, val target: String, val reason: String, val at: Long, val initiator: String)

    /**
     * Неизменное намерение (EC-AUD-023): что именно показал диалог подтверждения. Перед отправкой сверяется с текущими
     * настройками, сервером и поколением связи; изменилось — нужно новое согласие.
     */
    data class Intent(val systemId: String, val control: EnergyControlConfig, val value: String, val server: String?, val generation: Int,
                      val createdAt: Long)

    private class Pending(val key: String, val control: EnergyControlConfig, val target: String, val opId: Long, val generation: Int,
                          val startedAt: Long, var acked: Boolean, val initiator: String, val sentWall: Long,
                          /** Факт совпал раньше ответа HA: ждём ответ, отказ после факта — «результат неясен». */
                          var factSeen: Boolean = false)

    private val pending = HashMap<String, Pending>()
    private val last = HashMap<String, Status>()
    private var nextOp = 1L

    /** Статусы функций, которых больше нет (удалены плитка, система или функция), не копятся (EC-AUD-034). */
    fun retain(keys: Set<String>) { last.keys.retainAll(keys + pending.keys) }

    /** Результат команды: для журнала и перерисовки. Вызывается при каждом изменении состояния команды. */
    var onChange: ((systemId: String, control: EnergyControlConfig, status: Status) -> Unit)? = null

    private fun key(systemId: String, control: EnergyControlConfig) = "$systemId|${control.id}"

    fun status(systemId: String, control: EnergyControlConfig): Status? = last[key(systemId, control)]
    fun busy(systemId: String, control: EnergyControlConfig) = pending.containsKey(key(systemId, control))
    val anyPending get() = pending.isNotEmpty()
    /** По сущности уже идёт команда «Энергоцентра» (любой системы): общий арбитр с прежними плитками (EC-AUD-006). */
    fun busyEntity(entityId: String) = pending.values.any { it.control.entityId == entityId || it.control.readback == entityId }

    /** Что сейчас показывает HA (сырое состояние сущности факта); null — неизвестно. */
    fun current(control: EnergyControlConfig): String? {
        val source = inputs()
        if (!source.connected || !source.synced || control.readback.isBlank() || source.stale(control.readback)) return null
        return source.state(control.readback)?.takeIf { it != "unknown" && it != "unavailable" && it.isNotBlank() }
    }

    /** Варианты `select` из атрибутов сущности в HA. */
    fun options(control: EnergyControlConfig): List<String> {
        val array = inputs().attributes(control.entityId)?.optJSONArray("options") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
    }

    /** Пределы и шаг `number`: из HA, сужённые настройкой функции. */
    fun range(control: EnergyControlConfig): Triple<Double, Double, Double>? {
        val a = inputs().attributes(control.entityId) ?: return null
        val min = a.optDouble("min").takeIf { it.isFinite() } ?: return null
        val max = a.optDouble("max").takeIf { it.isFinite() } ?: return null
        val step = a.optDouble("step").takeIf { it.isFinite() && it > 0 } ?: 1.0
        val low = maxOf(min, control.min ?: min)
        val high = minOf(max, control.max ?: max)
        return if (low > high) null else Triple(low, high, step)
    }

    /** Начало сетки значений `number` — минимум сущности в HA, а не суженный предел функции (EC-AUD-011). */
    fun origin(control: EnergyControlConfig): Double? = inputs().attributes(control.entityId)?.optDouble("min")?.takeIf { it.isFinite() }

    fun unit(control: EnergyControlConfig): String = inputs().attributes(control.entityId)?.optString("unit_of_measurement").orEmpty()

    /** Вид управления по домену сущности. Скрипт — запуск без наблюдаемого результата. */
    fun shape(control: EnergyControlConfig): Shape = when (control.domain) {
        "select", "input_select" -> Shape.OPTIONS
        "number", "input_number" -> Shape.NUMBER
        "switch", "input_boolean", "automation" -> Shape.SWITCH
        "script" -> Shape.TRIGGER
        else -> Shape.UNSUPPORTED
    }
    enum class Shape { OPTIONS, NUMBER, SWITCH, TRIGGER, UNSUPPORTED }

    /** Почему команду сейчас нельзя отправить; null — можно. Проверяется и перед подтверждением, и сразу перед отправкой. */
    fun blocked(config: EnergyConfig, control: EnergyControlConfig, value: String, automated: Boolean = false): String? {
        if (config.demo.enabled) return "Демонстрация: команды в дом не отправляются"
        writeBlockedReason?.let { return it }
        if (config.readOnly) return "Плитка настроена более новой версией приложения"
        if (control.policy == EnergyPolicy.FORBIDDEN) return "Эта команда запрещена в настройках плитки"
        if (control.entityId.isBlank()) return "Не выбрана сущность Home Assistant"
        // Тот же ресурс под другой записью не обходит запрет (EC-AUD-003).
        if (config.controls.any { it.id != control.id && it.policy == EnergyPolicy.FORBIDDEN && (it.entityId == control.entityId || it.readback == control.readback) })
            return "Эта сущность запрещена в другой функции плитки"
        val shape = shape(control)
        if (shape == Shape.UNSUPPORTED) return "Сущностью ${control.entityId} панель управлять не умеет"
        if (shape == Shape.TRIGGER) return "Скрипт без проверяемого результата для энергосистемы не разрешён"
        val cap = EnergyCapabilities.of(control.kind) ?: return "Своя функция закрыта: панель не может проверить её действие"
        if (control.domain !in cap.domains) return "Для «${control.kind.title}» нужна сущность ${cap.domains.joinToString(" / ")}"
        val source = inputs()
        if (EnergyCapabilities.bms(config, control.entityId, source.attributes(control.entityId)?.optString("friendly_name")))
            return "Записи в BMS запрещены"
        if (!source.connected) return "Нет связи с Home Assistant"
        if (!source.synced) return "Идёт синхронизация с Home Assistant"
        if (server() == null) return "Сервер Home Assistant ещё не опознан"
        val state = source.state(control.entityId)
        if (state == null) return "В Home Assistant нет сущности ${control.entityId}"
        if (state == "unavailable" || source.stale(control.entityId)) return "Сущность управления недоступна"
        if (busy(config.systemId, control)) return "Команда уже отправлена — ждём подтверждения"
        if (foreignPending(control.entityId) || busyEntity(control.entityId) || busyEntity(control.readback))
            return "По этой сущности уже ждёт подтверждения другая команда"
        pending.values.firstOrNull { it.key.startsWith(config.systemId + "|") && it.control.kind.group == control.kind.group && it.control.id != control.id }
            ?.let { return "Сначала дождитесь «${it.control.label}»" }
        when (shape) {
            Shape.OPTIONS -> {
                val options = options(control)
                if (options.isEmpty()) return "Home Assistant не сообщил варианты для ${control.entityId}"
                if (value !in options) return "Варианта «$value» у сущности нет"
            }
            Shape.NUMBER -> {
                val number = value.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: return "Нужно число"
                val (min, max, step) = range(control) ?: return "Home Assistant не сообщил пределы для ${control.entityId}"
                if (number < min - 1e-9 || number > max + 1e-9) return "Допустимо от ${EnergyText.number(min, 1)} до ${EnergyText.number(max, 1)}"
                val steps = (number - (origin(control) ?: min)) / step
                if (abs(steps - Math.round(steps)) > 1e-6) return "Шаг значения — ${EnergyText.number(step, 2)}"
                cap.unit?.let { expected ->
                    val actual = unit(control).trim()
                    if (actual != expected) return if (actual.isEmpty()) "Home Assistant не сообщил единицу (нужно $expected)" else "Единица «$actual» не подходит (нужно $expected)"
                }
            }
            Shape.SWITCH -> if (value != "on" && value != "off") return "Нужно «on» или «off»"
            else -> Unit
        }
        if (same(control, current(control), value)) return "Уже установлено"
        // Неизвестное — отказ (EC-AUD-002): нужные показания свежие и подтверждены; остановка — всегда.
        EnergyCapabilities.missing(cap, value, state(config.systemId)).takeIf { it.isNotEmpty() }?.let { needs ->
            return "Нет данных для команды: " + needs.joinToString(", ") { it.title }
        }
        // Неизвестное текущее значение (нет факта) — не повод переключать вслепую; остановка — можно.
        if ((cap.stop == null || value != cap.stop) && current(control) == null) return "Неизвестно текущее значение ${control.readback}"
        if (automated && control.policy != EnergyPolicy.FREE && control.policy != EnergyPolicy.CONFIRM && control.policy != EnergyPolicy.PIN) return "Запрещено"
        return null
    }

    /** Намерение для диалога подтверждения; [Pair.second] — причина отказа. */
    fun prepare(config: EnergyConfig, control: EnergyControlConfig, value: String): Pair<Intent?, String?> {
        blocked(config, control, value)?.let { return null to it }
        return Intent(config.systemId, control, value, server(), generation(), now()) to null
    }

    /**
     * Отправка по согласию: функция, сервер и связь те же, что в диалоге, согласие не старше [INTENT_TTL_MS], PIN введён
     * для PIN-функции (EC-AUD-023). Иначе — отказ и новое подтверждение.
     */
    fun commit(intent: Intent, config: EnergyConfig, pinVerified: Boolean, initiator: String): String? {
        val fresh = config.controls.firstOrNull { it.id == intent.control.id }
            ?: intent.control.takeIf { it.kind == EnergyControlConfig.Kind.HA_AUTOMATION && config.rules.any { r -> r.haAutomation == it.entityId } }
        if (config.systemId != intent.systemId || fresh != intent.control) return "Настройки функции изменились — подтвердите заново"
        if (server() != intent.server || generation() != intent.generation) return "Связь с Home Assistant переподключилась — подтвердите заново"
        if (now() - intent.createdAt > INTENT_TTL_MS) return "Подтверждение устарело — подтвердите заново"
        if (fresh.policy == EnergyPolicy.PIN && !pinVerified) return "Нужен PIN"
        return execute(config, fresh, intent.value, initiator)
    }

    /** Фактическое значение совпало с целью (для чисел — с точностью до половины шага). */
    fun same(control: EnergyControlConfig, actual: String?, target: String): Boolean {
        actual ?: return false
        if (shape(control) == Shape.NUMBER) {
            val a = actual.replace(',', '.').toDoubleOrNull() ?: return false
            val t = target.replace(',', '.').toDoubleOrNull() ?: return false
            val step = range(control)?.third ?: 1.0
            return abs(a - t) <= step / 2 + 1e-9
        }
        return actual == target
    }

    /**
     * Отправить команду. Возвращает причину отказа или null, если команда ушла. Подтверждение пользователя и PIN — дело
     * экрана; здесь повторно проверяется всё остальное.
     */
    fun execute(config: EnergyConfig, control: EnergyControlConfig, value: String, initiator: String, automated: Boolean = false): String? {
        blocked(config, control, value, automated)?.let { return it }
        val (service, data) = when (shape(control)) {
            Shape.OPTIONS -> "select_option" to mapOf<String, Any>("option" to value)
            Shape.NUMBER -> "set_value" to mapOf<String, Any>("value" to value.replace(',', '.').toDouble())
            Shape.SWITCH -> (if (value == "on") "turn_on" else "turn_off") to emptyMap()
            Shape.TRIGGER -> "turn_on" to emptyMap()
            Shape.UNSUPPORTED -> return "Не поддерживается"
        }
        val key = key(config.systemId, control)
        val op = Pending(key, control, value, nextOp++, generation(), now(), acked = false, initiator = initiator, sentWall = wallNow())
        pending[key] = op
        publish(config.systemId, op, Phase.SENDING, "")
        val sent = send(control.domain, service, control.entityId, data) { result -> onResult(config.systemId, op, result) }
        if (!sent) {
            if (pending[key] === op) finish(config.systemId, op, Phase.FAILED, "команда не отправлена: нет соединения")
            // Не ушла — не «отправлено»: автоматика иначе сочла бы случай окна выполненным и не повторила бы.
            return "Команда не отправлена: нет соединения"
        }
        return null
    }

    private fun onResult(systemId: String, op: Pending, result: ServiceCommandResult) {
        // Запоздалый ответ на прежнюю команду не трогает новую.
        if (pending[op.key] !== op) return
        // Ответ прежнего соединения о новой операции не судит (EC-AUD-009).
        if (op.generation != generation()) { finish(systemId, op, Phase.UNCONFIRMED, "связь переподключилась — результат неизвестен"); return }
        when (result) {
            ServiceCommandResult.ACKNOWLEDGED -> {
                op.acked = true
                if (shape(op.control) == Shape.TRIGGER) finish(systemId, op, Phase.STARTED, "HA принял запуск; результата он не сообщает")
                // Факт проверяется заново и на ответе HA: совпадение, откатившееся до ответа, — не «выполнено» (EC-REV-005).
                else if (confirmed(op)) finish(systemId, op, Phase.DONE, evidence(op))
                else publish(systemId, op, Phase.WAITING, "HA принял команду; ждём факт")
            }
            ServiceCommandResult.REJECTED -> if (op.factSeen) finish(systemId, op, Phase.UNCONFIRMED, "HA отклонил команду, но значение совпало — проверьте")
                else finish(systemId, op, Phase.FAILED, "Home Assistant отклонил команду")
            ServiceCommandResult.SEND_FAILED -> finish(systemId, op, Phase.FAILED, "команда не отправлена")
            ServiceCommandResult.DISCONNECTED -> finish(systemId, op, Phase.UNCONFIRMED, "связь оборвалась — результат неизвестен")
            ServiceCommandResult.ACK_TIMEOUT -> finish(systemId, op, Phase.UNCONFIRMED, "Home Assistant не ответил — результат неизвестен")
        }
    }

    /** Пришло новое состояние сущности: возможно, это подтверждение ждущей команды. */
    fun onEntity(entityId: String) {
        pending.values.filter { it.control.readback == entityId }.toList().forEach { op ->
            if (!confirmed(op)) return@forEach
            // Факт до ответа HA: ждём ответ — отказ после совпадения не превращается в «выполнено» (EC-AUD-009).
            if (op.acked) finish(op.key.substringBefore('|'), op, Phase.DONE, evidence(op))
            else if (!op.factSeen) { op.factSeen = true; publish(op.key.substringBefore('|'), op, Phase.WAITING, "значение совпало; ждём ответ HA") }
        }
    }

    /** Факт совпал с целью и обновлён после отправки этой команды в этом же соединении. */
    private fun confirmed(op: Pending): Boolean {
        if (op.generation != generation() || !same(op.control, current(op.control), op.target)) return false
        // Без метки времени нельзя сказать, что факт обновлён после отправки: такое совпадение не подтверждает (EC-REV-005).
        val updated = inputs().updatedAt(op.control.readback) ?: return false
        return updated >= op.sentWall
    }

    /** Чем подтверждено: отдельный датчик факта или само состояние сущности в HA (оно может быть оптимистичным). */
    private fun evidence(op: Pending) = if (op.control.readbackEntity.isNotBlank() && op.control.readbackEntity != op.control.entityId)
        "подтверждено датчиком ${op.control.readbackEntity}" else "HA показал новое значение сущности (отдельного датчика факта нет)"

    /** Тайм-ауты: подтверждения нет дольше срока функции — «не подтверждено» (факт остаётся прежним, повтора нет). */
    fun tick() {
        val time = now()
        pending.values.filter { time - it.startedAt >= it.control.timeoutSec * 1_000L + ACK_GRACE_MS }.toList().forEach { op ->
            finish(op.key.substringBefore('|'), op, Phase.UNCONFIRMED, if (op.acked) "устройство не подтвердило изменение за ${op.control.timeoutSec} с" else "нет ответа Home Assistant")
        }
    }

    /** Связь с HA потеряна: ждущие команды — «результат неизвестен». После возврата связи они не повторяются. */
    fun disconnected() = pending.values.toList().forEach { finish(it.key.substringBefore('|'), it, Phase.UNCONFIRMED, "связь оборвалась — результат неизвестен") }

    private fun publish(systemId: String, op: Pending, phase: Phase, reason: String) {
        val status = Status(phase, op.target, reason, now(), op.initiator)
        last[op.key] = status
        onChange?.invoke(systemId, op.control, status)
    }

    private fun finish(systemId: String, op: Pending, phase: Phase, reason: String) {
        if (pending[op.key] === op) pending.remove(op.key)
        publish(systemId, op, phase, reason)
    }

    /** Подпись значения для человека: вариант — по словарю функции, число — с единицей, выключатель — словами. */
    fun label(control: EnergyControlConfig, value: String?): String {
        value ?: return "—"
        return when (shape(control)) {
            Shape.OPTIONS -> control.optionLabels[value]?.takeIf { it.isNotBlank() && it != value }?.let { "$it ($value)" } ?: value
            Shape.NUMBER -> value.replace(',', '.').toDoubleOrNull()?.let { EnergyText.number(it, if (it % 1.0 == 0.0) 0 else 1) + " " + unit(control) }?.trim() ?: value
            Shape.SWITCH -> if (value == "on") "Включено" else if (value == "off") "Выключено" else value
            else -> value
        }
    }

    companion object {
        const val ACK_GRACE_MS = 2_000L
        /** Сколько живёт согласие из диалога. */
        const val INTENT_TTL_MS = 90_000L

        /** Данные вызова `notify`: заголовок и текст. */
        fun notifyData(title: String, message: String): Map<String, Any> = mapOf("title" to title, "message" to message,
            "data" to JSONObject().put("tag", "energy_center"))
    }
}
