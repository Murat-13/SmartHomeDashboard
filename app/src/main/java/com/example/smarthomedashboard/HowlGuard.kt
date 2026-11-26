package com.example.smarthomedashboard

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Защита от акустической завязки на пути «микрофон планшета → домофон» (ТЗ docs/sound-engine-tz.md, этап 4). Когда домофон и
 * планшет стоят в одной комнате, голос из динамика домофона возвращается в микрофон планшета и уходит снова; на частоте, где
 * усиление петли больше единицы, растёт тон — «звон», затем свист. Основную часть петли убирает контур [DuplexEcho.room]; здесь —
 * страховка: одиночный тон, который держится и не слабеет, получает узкий режекторный фильтр (до [MAX_NOTCHES]).
 *
 * Тон завязки отличается от речи тремя признаками сразу: он один забирает больше половины громкости кадра, у него нет гармоник
 * (у гласной они есть) и он стоит точно на одной частоте дольше слога ([HOLD_FRAMES] кадров, ≈ 0,3 с), не слабея.
 * Задержки не добавляет: анализ идёт рядом, фильтры — обычные звенья.
 */
internal class HowlGuard(private val rate: Int = 16_000) {
    private val fft = Fft(FRAME)
    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2 * PI * (it + 0.5) / FRAME) }
    private val recent = DoubleArray(FRAME)
    private var filled = 0
    private val re = DoubleArray(FRAME)
    private val im = DoubleArray(FRAME)
    private val power = DoubleArray(FRAME / 2)
    private var bin = -1
    private var held = 0
    private var first = 0.0
    private var lowest = 0.0
    private var highest = 0.0
    private val notches = ArrayList<Pair<Double, SpeechFilter.Biquad>>()
    internal var log: (String) -> Unit = {}

    /** Частоты поставленных фильтров, Гц (для журнала и тестов). */
    val tones: List<Double> get() = notches.map { it.first }

    /** Обработать [count] отсчётов на месте. */
    fun process(pcm: ShortArray, count: Int) {
        for (i in 0 until count) {
            var x = pcm[i].toDouble()
            for (n in notches) x = n.second.step(x)
            pcm[i] = x.coerceIn(-32_767.0, 32_767.0).toInt().toShort()
            // Смотрим на то, что уходит в домофон (после уже поставленных фильтров): новый тон виден, прежний — нет.
            recent[filled] = x
            if (++filled == FRAME) {
                analyse()
                System.arraycopy(recent, HOP, recent, 0, FRAME - HOP)
                filled = FRAME - HOP
            }
        }
    }

    private fun analyse() {
        var total = 0.0
        for (i in 0 until FRAME) { re[i] = recent[i] * window[i]; im[i] = 0.0; total += recent[i] * recent[i] }
        if (sqrt(total / FRAME) < MIN_RMS) { held = 0; bin = -1; return }
        fft.forward(re, im)
        var sum = 0.0
        for (k in power.indices) { power[k] = re[k] * re[k] + im[k] * im[k]; sum += power[k] }
        val low = (MIN_HZ * FRAME / rate).toInt(); val high = (MAX_HZ * FRAME / rate).toInt().coerceAtMost(power.size - 2)
        var top = low
        for (k in low..high) if (power[k] > power[top]) top = k
        val tone = power[top - 1] + power[top] + power[top + 1]
        // Вторая гармоника и половинная частота: у голоса они есть, у завязки нет. Третью не смотрим — её даёт сам тон
        // завязки, когда упирается в ограничитель громкости.
        fun around(k: Int) = if (k < 2 || k >= power.size - 2) 0.0 else power[k - 1] + power[k] + power[k + 1]
        val others = maxOf(around(2 * top), around(top / 2))
        val alone = tone > ALONE * sum && others * CLEAN < tone
        // Частота точнее полосы — по соседям пика (парабола по логарифмам).
        val a = kotlin.math.ln(power[top - 1] + 1e-9); val b = kotlin.math.ln(power[top] + 1e-9); val c = kotlin.math.ln(power[top + 1] + 1e-9)
        val shift = if (a - 2 * b + c != 0.0) (0.5 * (a - c) / (a - 2 * b + c)).coerceIn(-0.5, 0.5) else 0.0
        val hz = (top + shift) * rate / FRAME
        if (alone && bin >= 0 && kotlin.math.abs(top - bin) <= 1) {
            lowest = minOf(lowest, hz); highest = maxOf(highest, hz)
            // Голос плавает по частоте и слабеет к концу звука; тон петли стоит на месте и не слабеет.
            if (tone < first * FADING || highest - lowest > max(STEADY_HZ, lowest * STEADY_PART)) { held = 0; bin = -1; return }
            if (++held >= HOLD_FRAMES) { notch((lowest + highest) / 2); held = 0; bin = -1 }
        } else if (alone) { bin = top; held = 1; first = tone; lowest = hz; highest = hz } else { held = 0; bin = -1 }
    }

    private fun notch(hz: Double) {
        if (notches.any { kotlin.math.abs(it.first - hz) < hz / (2 * Q) }) return // уже стоит: значит, тон не от петли — не углублять
        if (notches.size >= MAX_NOTCHES) notches.removeAt(0)
        notches.add(hz to SpeechFilter.Biquad.peak(rate, hz, -DEPTH_DB, Q))
        log("Завязка: тон %.0f Гц держится и не слабеет — поставлен узкий фильтр (всего %d)".format(hz, notches.size))
    }

    companion object {
        const val FRAME = 512
        const val HOP = 256
        const val MAX_NOTCHES = 4
        /** Тон держится 20 кадров по 16 мс (0,32 с) — дольше слога. */
        const val HOLD_FRAMES = 20
        /** За это время частота не уходит больше чем на 4 Гц (или на 1 %): у гласной высота голоса плавает сильнее. */
        private const val STEADY_HZ = 4.0
        private const val STEADY_PART = 0.01
        private const val MIN_RMS = 300.0
        private const val MIN_HZ = 300.0
        private const val MAX_HZ = 7_000.0
        /** Тон один забирает больше половины мощности кадра. */
        private const val ALONE = 0.5
        /** Гармоники слабее тона не меньше чем в 30 раз (15 дБ). */
        private const val CLEAN = 30.0
        /** За время наблюдения тон не стал слабее вдвое по мощности. */
        private const val FADING = 0.5
        private const val DEPTH_DB = 30.0
        private const val Q = 20.0
    }
}
