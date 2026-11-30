package com.example.smarthomedashboard

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Оценка энергии АКБ тремя способами (решение 4 владельца; docs/energy-center.md, «АКБ»):
 * - **заряд × ёмкость** — по паспортной ёмкости;
 * - **счёт энергии** — от опорной точки (заряд × ёмкость) интегрируется мощность на клеммах АКБ;
 * - **адаптивный** — заряд BMS остаётся якорем, а ёмкость уточняется по настоящим участкам заряда и разряда.
 *
 * Ёмкость учится только по пригодным участкам: одно направление, изменение заряда не меньше [MIN_WINDOW_PCT] пунктов,
 * без разрывов данных; кандидат в пределах [MIN_RATIO]…[MAX_RATIO] паспортной. Планшет сам АКБ не разряжает и не
 * заряжает ради обучения и ничего не пишет в BMS. Состояние сохраняется строкой ([save]) и переживает перезапуск;
 * смена состава АКБ или паспортной ёмкости начинает обучение заново.
 */
internal class EnergyBatteryEstimator(private val nominalKwh: Double, private val rules: EnergyConfig.BatteryRules,
                                      /** Отпечаток АКБ и источников ([EnergyConfig.batteryFingerprint]): обучение принадлежит ему (EC-AUD-025). */
                                      private val fingerprint: String = "") {
    /** Обученная ёмкость, кВт·ч; null — ещё не училась. */
    var learnedKwh: Double? = null
        private set
    var windows = 0
        private set
    var lastLearnedAt = 0L
        private set
    /** Последние принятые кандидаты ёмкости (для медианы и диагностики). */
    private val candidates = ArrayList<Double>()

    // Счёт энергии от опорной точки.
    private var anchorKwh: Double? = null
    private var integralKwh = 0.0
    private var lastAt = 0L
    private var lastW: Double? = null
    var drifted = false
        private set

    // Текущий участок обучения.
    private var windowSoc: Double? = null
    private var windowSign = 0
    private var windowInKwh = 0.0
    private var windowOutKwh = 0.0
    private var windowCovered = 0L
    private var windowStart = 0L
    private var lastSoc: Double? = null

    val capacityKwh: Double? get() = when (rules.estimation) {
        EnergyConfig.Estimation.ADAPTIVE -> learnedKwh ?: nominalKwh.takeIf { it > 0 }
        else -> nominalKwh.takeIf { it > 0 }
    }

    /** Здоровье по обученной ёмкости, %: оценка панели, не показание BMS. */
    val sohEstimate: Double? get() = learnedKwh?.takeIf { nominalKwh > 0 && windows >= CONFIDENT_WINDOWS }?.let { it / nominalKwh * 100 }

    /** Новое показание. [socPct] и [watts] — только живые значения (null — данных нет: счёт рвётся, участок бракуется). */
    fun update(socPct: Double?, watts: Double?, now: Long) {
        val previousW = lastW
        val dt = if (lastAt > 0) now - lastAt else 0L
        val usable = previousW != null && dt in 1..MAX_STEP_MS
        if (usable) {
            val kwh = previousW!! * dt / 3_600_000.0 / 1_000.0
            // Внутренняя энергия: заряд с потерями КПД заряда, разряд — с потерями КПД разряда.
            integralKwh += if (kwh >= 0) kwh * rules.etaCharge else kwh / rules.etaDischarge
            if (kwh >= 0) windowInKwh += kwh else windowOutKwh -= kwh
            windowCovered += dt
        } else if (lastAt > 0 && dt > MAX_STEP_MS) {
            // Разрыв: энергию за это время никто не мерил — опора и участок обучения сбрасываются.
            anchorKwh = null
            resetWindow(socPct, now)
        }
        lastAt = now
        lastW = watts
        if (watts == null) { anchorKwh = null; resetWindow(socPct, now) }

        val capacity = capacityKwh
        if (socPct != null && capacity != null) {
            val bySoc = capacity * socPct / 100.0
            val current = anchorKwh?.let { it + integralKwh }
            if (current == null) { anchorKwh = bySoc; integralKwh = 0.0; drifted = false }
            else {
                // Счёт и заряд BMS разошлись: до 5 пунктов — допуск, больше 10 — новая опора (и пометка).
                val gapPct = abs(current - bySoc) / capacity * 100
                drifted = gapPct > DRIFT_WARN_PCT
                if (gapPct > DRIFT_RESET_PCT) { anchorKwh = bySoc; integralKwh = 0.0 }
            }
        }
        learn(socPct, watts, now)
        lastSoc = socPct ?: lastSoc
    }

    private fun resetWindow(socPct: Double?, now: Long) {
        windowSoc = socPct; windowSign = 0; windowInKwh = 0.0; windowOutKwh = 0.0; windowCovered = 0L; windowStart = now
    }

    private fun learn(socPct: Double?, watts: Double?, now: Long) {
        if (socPct == null || watts == null) { resetWindow(socPct, now); return }
        val start = windowSoc
        if (start == null) { resetWindow(socPct, now); return }
        // Скачок заряда больше 5 пунктов за одно показание — BMS пересчитала заряд: участок бракуется.
        lastSoc?.let { if (abs(socPct - it) > SOC_JUMP_PCT) { resetWindow(socPct, now); return } }
        val sign = if (watts > rules.idleW) 1 else if (watts < -rules.idleW) -1 else 0
        if (windowSign == 0) windowSign = sign
        val delta = socPct - start
        val reversed = (windowSign > 0 && (sign < 0 || delta < -1.0)) || (windowSign < 0 && (sign > 0 || delta > 1.0))
        val atEdge = socPct >= 99.5 || socPct <= 0.5
        // Длинный участок в одну сторону тоже учит, не дожидаясь остановки (EC-AUD-025).
        val long = abs(delta) >= MAX_WINDOW_PCT
        if (reversed || atEdge || long || (sign == 0 && abs(delta) >= MIN_WINDOW_PCT)) {
            finishWindow(delta, now)
            resetWindow(socPct, now)
        }
    }

    private fun finishWindow(deltaPct: Double, now: Long) {
        val span = abs(deltaPct)
        val duration = now - windowStart
        if (span < MIN_WINDOW_PCT || duration <= 0 || windowCovered < duration * MIN_COVERAGE) return
        // Встречная энергия на участке (подзаряд при разряде и наоборот) больше 10 % — участок не «чистый».
        val main = if (deltaPct > 0) windowInKwh else windowOutKwh
        val counter = if (deltaPct > 0) windowOutKwh else windowInKwh
        if (main <= 0 || counter > main * 0.10) return
        val net = main - counter
        val candidate = (if (deltaPct > 0) net * rules.etaCharge else net / rules.etaDischarge) / (span / 100.0)
        accept(candidate, now)
    }

    /** Принять кандидата ёмкости, кВт·ч; false — отброшен как неправдоподобный. */
    internal fun accept(candidate: Double, now: Long): Boolean {
        if (!candidate.isFinite() || candidate <= 0) return false
        if (nominalKwh > 0 && (candidate < nominalKwh * MIN_RATIO || candidate > nominalKwh * MAX_RATIO)) return false
        // Выброс относительно уже принятых: дальше чем в 1,5 раза от медианы — не учим.
        if (candidates.size >= 2) {
            val median = candidates.sorted()[candidates.size / 2]
            if (candidate < median / 1.5 || candidate > median * 1.5) return false
        }
        candidates += candidate
        if (candidates.size > KEEP_CANDIDATES) candidates.removeAt(0)
        val current = learnedKwh
        // Первые участки — медиана; дальше — плавная подстройка: одна серия не меняет оценку резко.
        learnedKwh = if (current == null || candidates.size <= CONFIDENT_WINDOWS) candidates.sorted()[candidates.size / 2] else current + (candidate - current) * EMA
        windows++
        lastLearnedAt = now
        anchorKwh = null
        return true
    }

    fun estimate(socPct: Double?, averageW: Double?, idleW: Double): EnergyBatteryEstimate {
        val capacity = capacityKwh ?: return EnergyMath.estimate(0.0, socPct, rules, averageW, idleW)
        return when (rules.estimation) {
            EnergyConfig.Estimation.SOC -> EnergyMath.estimate(capacity, socPct, rules, averageW, idleW)
            EnergyConfig.Estimation.INTEGRAL -> {
                val counted = anchorKwh?.let { (it + integralKwh).coerceIn(0.0, capacity) }
                    ?: return EnergyMath.estimate(capacity, socPct, rules, averageW, idleW, "по заряду и паспортной ёмкости (счёт энергии ждёт опорной точки)")
                // Проценты для расчёта — из насчитанной энергии: между показаниями BMS остаток меняется плавно.
                EnergyMath.estimate(capacity, counted / capacity * 100, rules, averageW, idleW,
                    if (drifted) "счёт энергии (расходится с зарядом BMS)" else "счёт энергии по мощности", if (drifted) 0 else 1)
            }
            EnergyConfig.Estimation.ADAPTIVE -> {
                val learned = learnedKwh
                val method = when {
                    learned == null -> "по заряду и паспортной ёмкости (ёмкость ещё не уточнялась)"
                    windows < CONFIDENT_WINDOWS -> "адаптивный: ёмкость ${EnergyText.kwh(learned)} по $windows уч."
                    else -> "адаптивный: ёмкость ${EnergyText.kwh(learned)}"
                }
                EnergyMath.estimate(capacity, socPct, rules, averageW, idleW, method, when { learned == null -> 0; windows < CONFIDENT_WINDOWS -> 1; else -> 2 })
            }
        }
    }

    /** Сбросить обучение (кнопка в диагностике, под подтверждением). */
    fun reset() {
        learnedKwh = null; windows = 0; lastLearnedAt = 0L; candidates.clear(); anchorKwh = null; integralKwh = 0.0
        resetWindow(null, 0L); lastAt = 0L; lastW = null; drifted = false
    }

    fun save(): String = JSONObject().put("nominal", nominalKwh).put("fp", fingerprint).put("learned", learnedKwh ?: JSONObject.NULL).put("windows", windows)
        .put("learned_at", lastLearnedAt).put("candidates", JSONArray(candidates)).toString()

    companion object {
        const val MIN_WINDOW_PCT = 20.0
        const val MAX_WINDOW_PCT = 40.0
        const val MIN_COVERAGE = 0.95
        const val MIN_RATIO = 0.4
        const val MAX_RATIO = 1.2
        const val EMA = 0.15
        const val CONFIDENT_WINDOWS = 3
        const val KEEP_CANDIDATES = 9
        const val MAX_STEP_MS = 150_000L
        const val DRIFT_WARN_PCT = 5.0
        const val DRIFT_RESET_PCT = 10.0
        const val SOC_JUMP_PCT = 5.0

        /** Восстановить обучение; другая паспортная ёмкость — обучение не переносится. */
        fun restore(state: String?, nominalKwh: Double, rules: EnergyConfig.BatteryRules, fingerprint: String = ""): EnergyBatteryEstimator {
            val estimator = EnergyBatteryEstimator(nominalKwh, rules, fingerprint)
            val json = try { JSONObject(state ?: return estimator) } catch (_: Exception) { return estimator }
            if (abs(json.optDouble("nominal", -1.0) - nominalKwh) > 1e-6) return estimator
            // Другая АКБ (даже той же ёмкости), другие датчики или КПД — прежнее обучение не подходит.
            if (json.optString("fp") != fingerprint) return estimator
            json.optJSONArray("candidates")?.let { a -> for (i in 0 until a.length()) a.optDouble(i).takeIf { it.isFinite() && it > 0 }?.let { estimator.candidates += it } }
            estimator.learnedKwh = if (json.isNull("learned")) null else json.optDouble("learned").takeIf { it.isFinite() && it > 0 }
            estimator.windows = json.optInt("windows", 0).coerceAtLeast(0)
            estimator.lastLearnedAt = json.optLong("learned_at", 0L)
            return estimator
        }
    }
}
