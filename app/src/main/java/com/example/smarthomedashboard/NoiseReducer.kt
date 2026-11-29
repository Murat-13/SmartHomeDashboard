package com.example.smarthomedashboard

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Шумоподавление голоса хозяина перед усилением (ТЗ docs/sound-engine-tz.md, этап 1). С метра микрофон планшета пишет речь
 * тихо, автоусиление поднимает её до ×40 — и вместе с ней шум комнаты и самого микрофона. Здесь шум убирается по частотам:
 * ровный фон оценивается по минимумам громкости каждой полосы за полторы секунды (речь в полосе всё время прерывается, шум —
 * нет), полоса ослабляется тем сильнее, чем меньше в ней речи, но не больше чем на [FLOOR_DB] дБ — без «бульканья».
 *
 * Кадры по 8 мс с перекрытием вдвое (шаг 4 мс); задержка постоянная — [LATENCY] отсчётов (8 мс при 16 кГц).
 */
internal class NoiseReducer(floorDb: Double = FLOOR_DB) {
    private val floor = Math.pow(10.0, -floorDb / 20.0)
    private val fft = Fft(FRAME)
    private val window = DoubleArray(FRAME) { sin(PI * (it + 0.5) / FRAME) }
    private val bins = FRAME / 2 + 1
    private val re = DoubleArray(FRAME)
    private val im = DoubleArray(FRAME)
    private val last = DoubleArray(HOP)
    private val now = DoubleArray(HOP)
    private val tail = DoubleArray(HOP)
    private val ready = DoubleArray(HOP)
    private var filled = 0

    private val power = DoubleArray(bins)
    private val noise = DoubleArray(bins)
    private val lowest = DoubleArray(bins) { Double.MAX_VALUE }
    private val ring = Array(PARTS) { DoubleArray(bins) { Double.MAX_VALUE } }
    private var ringAt = 0
    private var inPart = 0
    private var frames = 0L
    private val gainPrev = DoubleArray(bins) { 1.0 }
    private val snrPrev = DoubleArray(bins)
    private val gain = DoubleArray(bins)

    /** Насколько последний кадр ослаблен в среднем (1 — не тронут); для журнала и тестов. */
    var passed = 1.0
        private set

    /** Очистить [count] отсчётов на месте. */
    fun process(pcm: ShortArray, count: Int) {
        for (i in 0 until count) {
            now[filled] = pcm[i].toDouble()
            pcm[i] = ready[filled].coerceIn(-32_768.0, 32_767.0).toInt().toShort()
            if (++filled == HOP) { frame(); filled = 0 }
        }
    }

    private fun frame() {
        for (i in 0 until HOP) { re[i] = last[i] * window[i]; re[HOP + i] = now[i] * window[HOP + i] }
        im.fill(0.0)
        System.arraycopy(now, 0, last, 0, HOP)
        fft.forward(re, im)
        track()
        var kept = 0.0; var all = 0.0
        for (b in 0 until bins) {
            val p = re[b] * re[b] + im[b] * im[b]
            val snr = if (noise[b] > 0) p / noise[b] else 1e6
            // Оценка «речь к шуму» по прошлому кадру и нынешнему (decision-directed): усиление не скачет от кадра к кадру.
            val prior = SMOOTH * gainPrev[b] * gainPrev[b] * snrPrev[b] + (1 - SMOOTH) * max(snr - 1.0, 0.0)
            val g = max(prior / (1.0 + prior), floor)
            gain[b] = g; gainPrev[b] = g; snrPrev[b] = snr
            kept += g * g * p; all += p
        }
        passed = if (all > 0) kept / all else 1.0
        for (b in 0 until bins) {
            // Соседние полосы сглаживаются: одиночные «всплывшие» полосы шума и дают бульканье.
            val g = if (b == 0 || b == bins - 1) gain[b] else 0.25 * gain[b - 1] + 0.5 * gain[b] + 0.25 * gain[b + 1]
            re[b] *= g; im[b] *= g
            if (b in 1 until bins - 1) { re[FRAME - b] *= g; im[FRAME - b] *= g }
        }
        fft.inverse(re, im)
        for (i in 0 until HOP) { ready[i] = tail[i] + re[i] * window[i]; tail[i] = re[HOP + i] * window[HOP + i] }
    }

    /** Шум полосы — наименьшая сглаженная громкость за [PARTS] × [PART_FRAMES] кадров (≈ 1,5 с), с поправкой [BIAS]. */
    private fun track() {
        frames++
        for (b in 0 until bins) {
            val p = re[b] * re[b] + im[b] * im[b]
            power[b] = if (frames == 1L) p else POWER_SMOOTH * power[b] + (1 - POWER_SMOOTH) * p
            if (power[b] < lowest[b]) lowest[b] = power[b]
            var low = lowest[b]
            for (part in ring) low = min(low, part[b])
            noise[b] = BIAS * low
        }
        if (++inPart >= PART_FRAMES) {
            inPart = 0
            System.arraycopy(lowest, 0, ring[ringAt], 0, bins)
            ringAt = (ringAt + 1) % PARTS
            System.arraycopy(power, 0, lowest, 0, bins)
        }
    }

    companion object {
        const val FRAME = 128
        const val HOP = FRAME / 2
        const val LATENCY = FRAME
        /** Шум ослабляется не больше чем на 15 дБ: глубже — слышны «булькающие» остатки и теряются тихие согласные. */
        const val FLOOR_DB = 15.0
        private const val SMOOTH = 0.96
        private const val POWER_SMOOTH = 0.8
        private const val PARTS = 8
        private const val PART_FRAMES = 47
        /** Минимум сглаженной громкости ниже её среднего: поправка к оценке шума. */
        private const val BIAS = 2.5
    }
}
