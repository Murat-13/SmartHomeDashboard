package com.example.smarthomedashboard

import org.json.JSONObject
import kotlin.math.abs

/** До приёмки защиты управления Энергоцентр работает в режиме наблюдения. */
internal object EnergyWritePolicy {
    val blockedReason: String? = "В этой версии Энергоцентр только наблюдает. Управление через Home Assistant отключено."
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
    val writeBlockedReason: String? = EnergyWritePolicy.blockedReason
) {
    val canWrite get() = writeBlockedReason == null
    enum class Phase(val title: String) { SENDING("Отправка…"), WAITING("Ждём подтверждения…"), DONE("Выполнено"), FAILED("Ошибка"), UNCONFIRMED("Не подтверждено") }

    data class Status(val phase: Phase, val target: String, val reason: String, val at: Long, val initiator: String)

    private class Pending(val key: String, val control: EnergyControlConfig, val target: String, val opId: Long, val generation: Int,
                          val startedAt: Long, var acked: Boolean, val initiator: String)

    private val pending = HashMap<String, Pending>()
    private val last = HashMap<String, Status>()
    private var nextOp = 1L

    /** Результат команды: для журнала и перерисовки. Вызывается при каждом изменении состояния команды. */
    var onChange: ((systemId: String, control: EnergyControlConfig, status: Status) -> Unit)? = null

    private fun key(systemId: String, control: EnergyControlConfig) = "$systemId|${control.id}"

    fun status(systemId: String, control: EnergyControlConfig): Status? = last[key(systemId, control)]
    fun busy(systemId: String, control: EnergyControlConfig) = pending.containsKey(key(systemId, control))
    val anyPending get() = pending.isNotEmpty()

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

    fun unit(control: EnergyControlConfig): String = inputs().attributes(control.entityId)?.optString("unit_of_measurement").orEmpty()

    /** Вид управления по домену сущности. */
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
        val shape = shape(control)
        if (shape == Shape.UNSUPPORTED) return "Сущностью ${control.entityId} панель управлять не умеет"
        val source = inputs()
        if (!source.connected) return "Нет связи с Home Assistant"
        if (!source.synced) return "Идёт синхронизация с Home Assistant"
        val state = source.state(control.entityId)
        if (state == null) return "В Home Assistant нет сущности ${control.entityId}"
        if (state == "unavailable" || source.stale(control.entityId)) return "Сущность управления недоступна"
        if (busy(config.systemId, control)) return "Команда уже отправлена — ждём подтверждения"
        if (foreignPending(control.entityId)) return "По этой сущности уже ждёт подтверждения другая команда"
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
                val steps = (number - min) / step
                if (abs(steps - Math.round(steps)) > 1e-6) return "Шаг значения — ${EnergyText.number(step, 2)}"
            }
            Shape.SWITCH -> if (value != "on" && value != "off") return "Нужно «on» или «off»"
            else -> Unit
        }
        if (shape != Shape.TRIGGER && same(control, current(control), value)) return "Уже установлено"
        if (automated && control.policy != EnergyPolicy.FREE && control.policy != EnergyPolicy.CONFIRM && control.policy != EnergyPolicy.PIN) return "Запрещено"
        return null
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
        val op = Pending(key, control, value, nextOp++, generation(), now(), acked = false, initiator = initiator)
        pending[key] = op
        publish(config.systemId, op, Phase.SENDING, "")
        val sent = send(control.domain, service, control.entityId, data) { result -> onResult(config.systemId, op, result) }
        if (!sent && pending[key] === op) finish(config.systemId, op, Phase.FAILED, "команда не отправлена: нет соединения")
        return null
    }

    private fun onResult(systemId: String, op: Pending, result: ServiceCommandResult) {
        // Запоздалый ответ на прежнюю команду не трогает новую.
        if (pending[op.key] !== op) return
        when (result) {
            ServiceCommandResult.ACKNOWLEDGED -> {
                op.acked = true
                if (shape(op.control) == Shape.TRIGGER) finish(systemId, op, Phase.DONE, "скрипт запущен (факт выполнения HA не сообщает)")
                else if (same(op.control, current(op.control), op.target)) finish(systemId, op, Phase.DONE, "")
                else publish(systemId, op, Phase.WAITING, "")
            }
            ServiceCommandResult.REJECTED -> finish(systemId, op, Phase.FAILED, "Home Assistant отклонил команду")
            ServiceCommandResult.SEND_FAILED -> finish(systemId, op, Phase.FAILED, "команда не отправлена")
            ServiceCommandResult.DISCONNECTED -> finish(systemId, op, Phase.UNCONFIRMED, "связь оборвалась — результат неизвестен")
            ServiceCommandResult.ACK_TIMEOUT -> finish(systemId, op, Phase.UNCONFIRMED, "Home Assistant не ответил — результат неизвестен")
        }
    }

    /** Пришло новое состояние сущности: возможно, это подтверждение ждущей команды. */
    fun onEntity(entityId: String) {
        pending.values.filter { it.control.readback == entityId }.toList().forEach { op ->
            // Факт до ответа «принято» тоже считается: оборудование могло ответить раньше.
            if (same(op.control, current(op.control), op.target)) finish(op.key.substringBefore('|'), op, Phase.DONE, "")
        }
    }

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

        /** Данные вызова `notify`: заголовок и текст. */
        fun notifyData(title: String, message: String): Map<String, Any> = mapOf("title" to title, "message" to message,
            "data" to JSONObject().put("tag", "energy_center"))
    }
}
